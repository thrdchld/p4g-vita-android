#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <dirent.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>
#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <filesystem>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
extern "C" {
#include "vitarecomp/cpu.h"
#include "vitarecomp/mem.h"
}
namespace fs = std::filesystem;
namespace {
constexpr const char *TAG = "VitaAndroidHost";
constexpr uint32_t ERRNO_BASE = 0x80010000u;
constexpr uint32_t MAX_IO = 64u * 1024u * 1024u;
constexpr int SCE_O_RDONLY = 1, SCE_O_WRONLY = 2, SCE_O_RDWR = 3;
constexpr int SCE_O_NBLOCK = 0x0004, SCE_O_NOWAIT = 0x8000;
constexpr int SCE_O_APPEND = 0x100, SCE_O_CREAT = 0x200;
constexpr int SCE_O_TRUNC = 0x400, SCE_O_EXCL = 0x800;
struct Mount { fs::path root; bool writable; };
struct VitaDateTime {
    uint16_t year, month, day, hour, minute, second;
    uint32_t microsecond;
};
struct VitaStat {
    uint32_t mode, attr;
    uint64_t size;
    VitaDateTime ctime, atime, mtime;
    uint32_t private_data[6];
};
struct VitaDirent { VitaStat stat; char name[256]; uint32_t private_data, dummy; };
static_assert(sizeof(VitaStat)==0x58, "SceIoStat size");
static_assert(sizeof(VitaDirent)==0x160, "SceIoDirent size");
struct FileHandle { int fd = -1; std::mutex mutex; ~FileHandle(){ if(fd>=0) ::close(fd); } };
struct DirectoryHandle {
    DIR *dir = nullptr; fs::path path; std::mutex mutex;
    ~DirectoryHandle(){ if(dir) closedir(dir); }
};
std::mutex g_mutex;
std::unordered_map<std::string, Mount> g_mounts;
std::unordered_map<uint32_t, std::shared_ptr<FileHandle>> g_files;
std::unordered_map<uint32_t, std::shared_ptr<DirectoryHandle>> g_directories;
std::atomic<uint32_t> g_next_uid{0x1000};
uint32_t err(int e) { if(e<=0)e=EIO; return ERRNO_BASE | (static_cast<uint32_t>(e)&0xffffu); }
void fail(int e) { r0=err(e); }
void success(int value) { r0=static_cast<uint32_t>(value); }
bool guest_string(uint32_t address, std::string *out) {
    uint32_t available=vita_mem_avail(address);
    if(!available||!out)return false;
    uint32_t length=std::min<uint32_t>(available,4096);
    const char *p=static_cast<const char*>(vita_mem_ptr(address,length));
    if(!p)return false;
    const void *end=memchr(p,0,length);
    if(!end)return false;
    out->assign(p,static_cast<const char*>(end)-p);
    return true;
}
bool resolve(const std::string &guest,bool write,fs::path *host) {
    if(!host||guest.empty()){errno=EINVAL;return false;}
    size_t colon=guest.find(':');
    std::string mount=colon==std::string::npos?"app0":guest.substr(0,colon);
    std::string relative=colon==std::string::npos?guest:guest.substr(colon+1);
    Mount root;
    { std::lock_guard<std::mutex> lock(g_mutex); auto it=g_mounts.find(mount);
      if(it==g_mounts.end()){errno=ENODEV;return false;} root=it->second; }
    if(write&&!root.writable){errno=EROFS;return false;}
    std::replace(relative.begin(),relative.end(),'\\','/');
    while(!relative.empty()&&relative.front()=='/')relative.erase(relative.begin());
    fs::path rel=fs::u8path(relative);
    for(const auto &part:rel)if(part==".."){errno=EACCES;return false;}
    std::error_code ec;
    fs::path canonical_root=fs::weakly_canonical(root.root,ec);
    if(ec){errno=EIO;return false;}
    fs::path candidate=fs::weakly_canonical(canonical_root/rel,ec);
    if(ec){errno=EIO;return false;}
    fs::path within=candidate.lexically_relative(canonical_root);
    if(within.is_absolute()||(!within.empty()&&*within.begin()=="..")){errno=EACCES;return false;}
    *host=candidate;return true;
}
std::shared_ptr<FileHandle> get_file(uint32_t uid){
    std::lock_guard<std::mutex> lock(g_mutex);auto it=g_files.find(uid);
    return it==g_files.end()?nullptr:it->second;
}
std::shared_ptr<DirectoryHandle> get_directory(uint32_t uid){
    std::lock_guard<std::mutex> lock(g_mutex);auto it=g_directories.find(uid);
    return it==g_directories.end()?nullptr:it->second;
}
void fill_datetime(time_t value, VitaDateTime *out){
    memset(out,0,sizeof(*out));
    struct tm local{};
    if(!localtime_r(&value,&local))return;
    out->year=static_cast<uint16_t>(local.tm_year+1900);
    out->month=static_cast<uint16_t>(local.tm_mon+1);
    out->day=static_cast<uint16_t>(local.tm_mday);
    out->hour=static_cast<uint16_t>(local.tm_hour);
    out->minute=static_cast<uint16_t>(local.tm_min);
    out->second=static_cast<uint16_t>(local.tm_sec);
}
void fill_stat(const struct stat &st, VitaStat *out){
    memset(out,0,sizeof(*out));
    out->mode=(S_ISDIR(st.st_mode)?0010000u:0020000u)|
              (static_cast<uint32_t>(st.st_mode)&0777u);
    out->attr=S_ISDIR(st.st_mode)?0x10u:0x20u;
    out->size=static_cast<uint64_t>(st.st_size);
    fill_datetime(st.st_ctime,&out->ctime);
    fill_datetime(st.st_atime,&out->atime);
    fill_datetime(st.st_mtime,&out->mtime);
}
}
extern "C" void vita_hle_io_init(const char *game_root,const char *data_root) {
    if(!game_root||!data_root)return;
    std::error_code ec;
    fs::path game=fs::absolute(fs::u8path(game_root),ec);if(ec)return;
    fs::path data=fs::absolute(fs::u8path(data_root),ec);if(ec)return;
    fs::path ux0=data/"ux0",savedata=ux0/"data"/"PCSE00120";
    fs::path temp=data/"temp",cache=data/"cache";
    fs::create_directories(savedata,ec);fs::create_directories(temp,ec);
    fs::create_directories(cache,ec);
    {std::lock_guard<std::mutex> lock(g_mutex);g_mounts.clear();
     g_mounts.emplace("app0",Mount{game,false});
     g_mounts.emplace("ux0",Mount{ux0,true});
     g_mounts.emplace("savedata0",Mount{savedata,true});
     g_mounts.emplace("temp0",Mount{temp,true});
     g_mounts.emplace("cache0",Mount{cache,true});}
    __android_log_print(ANDROID_LOG_INFO,TAG,
        "VITA_IO_MOUNTS app0=%s ux0=%s savedata0=%s temp0=%s cache0=%s",
        game.c_str(),ux0.c_str(),savedata.c_str(),temp.c_str(),cache.c_str());
}
extern "C" void vita_hle_sceIoOpen(void) {
    std::string guest;if(!guest_string(r0,&guest)){fail(EFAULT);return;}
    int flags=static_cast<int>(r1),access=flags&3;
    bool write=access==SCE_O_WRONLY||access==SCE_O_RDWR||
        (flags&(SCE_O_CREAT|SCE_O_TRUNC|SCE_O_APPEND));
    fs::path path;if(!resolve(guest,write,&path)){fail(errno);return;}
    int host_flags=O_CLOEXEC;
    if(access==SCE_O_RDONLY)host_flags|=O_RDONLY;
    else if(access==SCE_O_WRONLY)host_flags|=O_WRONLY;
    else if(access==SCE_O_RDWR)host_flags|=O_RDWR;
    else {fail(EINVAL);return;}
    if(flags&SCE_O_APPEND)host_flags|=O_APPEND;
    if(flags&SCE_O_CREAT)host_flags|=O_CREAT;
    if(flags&SCE_O_TRUNC)host_flags|=O_TRUNC;
    if(flags&SCE_O_EXCL)host_flags|=O_EXCL;
    if(flags&(SCE_O_NBLOCK|SCE_O_NOWAIT))host_flags|=O_NONBLOCK;
    int fd=open(path.c_str(),host_flags,static_cast<mode_t>(r2&0777u));
    if(fd<0){fail(errno);return;}
    auto handle=std::make_shared<FileHandle>();handle->fd=fd;
    uint32_t uid=g_next_uid.fetch_add(1,std::memory_order_relaxed);
    {std::lock_guard<std::mutex> lock(g_mutex);g_files.emplace(uid,std::move(handle));}
    success(static_cast<int>(uid));
}
extern "C" void vita_hle_sceIoClose(void) {
    std::shared_ptr<FileHandle> h;
    {std::lock_guard<std::mutex> lock(g_mutex);auto it=g_files.find(r0);
     if(it==g_files.end()){fail(EBADF);return;}h=it->second;g_files.erase(it);}
    std::lock_guard<std::mutex> lock(h->mutex);
    int fd=h->fd;h->fd=-1;if(::close(fd)!=0){fail(errno);return;}success(0);
}
extern "C" void vita_hle_sceIoRead(void) {
    auto h=get_file(r0);if(!h){fail(EBADF);return;}
    uint32_t size=r2;if(size>MAX_IO||size>vita_mem_avail(r1)){fail(EFAULT);return;}
    void *buffer=size?vita_mem_ptr(r1,size):nullptr;if(size&&!buffer){fail(EFAULT);return;}
    std::lock_guard<std::mutex> lock(h->mutex);ssize_t n=read(h->fd,buffer,size);
    if(n<0)fail(errno);else success(static_cast<int>(n));
}
extern "C" void vita_hle_sceIoWrite(void) {
    auto h=get_file(r0);if(!h){fail(EBADF);return;}
    uint32_t size=r2;if(size>MAX_IO||size>vita_mem_avail(r1)){fail(EFAULT);return;}
    const void *buffer=size?vita_mem_ptr(r1,size):nullptr;if(size&&!buffer){fail(EFAULT);return;}
    std::lock_guard<std::mutex> lock(h->mutex);ssize_t n=write(h->fd,buffer,size);
    if(n<0)fail(errno);else success(static_cast<int>(n));
}
extern "C" void vita_hle_sceIoLseek32(void) {
    auto h=get_file(r0);if(!h){fail(EBADF);return;}
    std::lock_guard<std::mutex> lock(h->mutex);
    off_t n=lseek(h->fd,static_cast<off_t>(static_cast<int32_t>(r1)),static_cast<int>(r2));
    if(n<0)fail(errno);else success(static_cast<int>(n));
}
extern "C" void vita_hle_sceIoLseek(void) {
    auto h=get_file(r0);if(!h){fail(EBADF);r1=0;return;}
    int64_t offset=static_cast<int64_t>((static_cast<uint64_t>(r3)<<32)|r2);
    std::lock_guard<std::mutex> lock(h->mutex);
    off_t n=lseek(h->fd,static_cast<off_t>(offset),static_cast<int>(r4));
    if(n<0){fail(errno);r1=0;return;}
    r0=static_cast<uint32_t>(static_cast<uint64_t>(n));
    r1=static_cast<uint32_t>(static_cast<uint64_t>(n)>>32);
}
extern "C" void vita_hle_sceIoGetstat(void) {
    std::string guest;if(!guest_string(r0,&guest)){fail(EFAULT);return;}
    fs::path path;if(!resolve(guest,false,&path)){fail(errno);return;}
    struct stat st{};if(stat(path.c_str(),&st)!=0){fail(errno);return;}
    auto *out=static_cast<VitaStat*>(vita_mem_ptr(r1,sizeof(VitaStat)));
    if(!out){fail(EFAULT);return;}
    fill_stat(st,out);
    success(0);
}
extern "C" void vita_hle_sceIoDopen(void) {
    std::string guest;if(!guest_string(r0,&guest)){fail(EFAULT);return;}
    fs::path path;if(!resolve(guest,false,&path)){fail(errno);return;}
    DIR *dir=opendir(path.c_str());if(!dir){fail(errno);return;}
    auto handle=std::make_shared<DirectoryHandle>();handle->dir=dir;handle->path=path;
    uint32_t uid=g_next_uid.fetch_add(1,std::memory_order_relaxed);
    {std::lock_guard<std::mutex> lock(g_mutex);g_directories.emplace(uid,std::move(handle));}
    success(static_cast<int>(uid));
}
extern "C" void vita_hle_sceIoDread(void) {
    auto handle=get_directory(r0);if(!handle){fail(EBADF);return;}
    auto *out=static_cast<VitaDirent*>(vita_mem_ptr(r1,sizeof(VitaDirent)));
    if(!out){fail(EFAULT);return;}
    std::lock_guard<std::mutex> lock(handle->mutex);
    errno=0;struct dirent *entry=readdir(handle->dir);
    if(!entry){if(errno)fail(errno);else success(0);return;}
    memset(out,0,sizeof(*out));
    size_t n=strnlen(entry->d_name,sizeof(out->name)-1);
    memcpy(out->name,entry->d_name,n);out->name[n]=0;
    struct stat st{};fs::path child=handle->path/entry->d_name;
    if(stat(child.c_str(),&st)==0)fill_stat(st,&out->stat);
    success(1);
}
extern "C" void vita_hle_sceIoDclose(void) {
    std::shared_ptr<DirectoryHandle> handle;
    {std::lock_guard<std::mutex> lock(g_mutex);auto it=g_directories.find(r0);
     if(it==g_directories.end()){fail(EBADF);return;}handle=it->second;g_directories.erase(it);}
    std::lock_guard<std::mutex> lock(handle->mutex);
    DIR *dir=handle->dir;handle->dir=nullptr;
    if(closedir(dir)!=0){fail(errno);return;}success(0);
}
extern "C" void vita_hle_sceIoMkdir(void) {
    std::string guest;if(!guest_string(r0,&guest)){fail(EFAULT);return;}
    fs::path path;if(!resolve(guest,true,&path)){fail(errno);return;}
    if(mkdir(path.c_str(),static_cast<mode_t>(r1&0777u))!=0)fail(errno);
    else success(0);
}
extern "C" void vita_hle_sceIoRmdir(void) {
    std::string guest;if(!guest_string(r0,&guest)){fail(EFAULT);return;}
    fs::path path;if(!resolve(guest,true,&path)){fail(errno);return;}
    if(rmdir(path.c_str())!=0)fail(errno);else success(0);
}
extern "C" void vita_hle_sceIoRemove(void) {
    std::string guest;if(!guest_string(r0,&guest)){fail(EFAULT);return;}
    fs::path path;if(!resolve(guest,true,&path)){fail(errno);return;}
    if(unlink(path.c_str())!=0)fail(errno);else success(0);
}
extern "C" void vita_hle_sceIoRename(void) {
    std::string old_guest,new_guest;
    if(!guest_string(r0,&old_guest)||!guest_string(r1,&new_guest)){fail(EFAULT);return;}
    fs::path old_path,new_path;
    if(!resolve(old_guest,true,&old_path)||!resolve(new_guest,true,&new_path)){fail(errno);return;}
    if(rename(old_path.c_str(),new_path.c_str())!=0)fail(errno);else success(0);
}
extern "C" void vita_hle_sceIoGetstatByFd(void) {
    auto handle=get_file(r0);if(!handle){fail(EBADF);return;}
    auto *out=static_cast<VitaStat*>(vita_mem_ptr(r1,sizeof(VitaStat)));
    if(!out){fail(EFAULT);return;}
    std::lock_guard<std::mutex> lock(handle->mutex);
    struct stat st{};if(fstat(handle->fd,&st)!=0){fail(errno);return;}
    fill_stat(st,out);success(0);
}
extern "C" void vita_hle_sceIoSyncByFd(void) {
    auto handle=get_file(r0);if(!handle){fail(EBADF);return;}
    std::lock_guard<std::mutex> lock(handle->mutex);
    if(fsync(handle->fd)!=0)fail(errno);else success(0);
}
extern "C" void vita_hle_sceIoSync(void) { sync(); success(0); }
