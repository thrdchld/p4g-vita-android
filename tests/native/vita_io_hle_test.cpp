#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <android/log.h>
#include <cassert>
#include <cerrno>
#include <cstdlib>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <string>
#include <unistd.h>
extern "C" {
#include "vitarecomp/cpu.h"
#include "vitarecomp/mem.h"
void vita_hle_io_init(const char *,const char *);
void vita_hle_sceIoOpen(void);void vita_hle_sceIoRead(void);
void vita_hle_sceIoWrite(void);void vita_hle_sceIoClose(void);
void vita_hle_sceIoLseek32(void);void vita_hle_sceIoGetstat(void);
void vita_hle_sceIoDopen(void);void vita_hle_sceIoDread(void);
void vita_hle_sceIoDclose(void);void vita_hle_sceIoMkdir(void);
void vita_hle_sceIoRmdir(void);void vita_hle_sceIoRemove(void);
void vita_hle_sceIoRename(void);void vita_hle_sceIoGetstatByFd(void);
void vita_hle_sceIoSyncByFd(void);
}
static constexpr uint32_t BASE=0x81000000u;
static uint8_t memory[1<<20];
extern "C" {
uint32_t r0,r1,r2,r3,r4,r5,r6,r7,r8,r9,r10,r11,r12,sp,lr;
int flag_n,flag_z,flag_c,flag_v;
void *vita_mem_ptr(uint32_t address,uint32_t length){
 if(address<BASE||static_cast<uint64_t>(address-BASE)+length>sizeof(memory))return nullptr;
 return memory+(address-BASE);
}
uint32_t vita_mem_avail(uint32_t address){
 if(address<BASE||address>=BASE+sizeof(memory))return 0;
 return BASE+sizeof(memory)-address;
}
}
int __android_log_print(int,const char*,const char*,...){return 0;}
static void guest_string(uint32_t address,const char *value){
 size_t n=strlen(value)+1;void *p=vita_mem_ptr(address,static_cast<uint32_t>(n));
 assert(p);memcpy(p,value,n);
}
int main(){
 char temp[]="/tmp/vita-io-hle-XXXXXX";char *root=mkdtemp(temp);assert(root);
 std::filesystem::path base(root),game=base/"game",data=base/"data";
 std::filesystem::create_directories(game/"data");
 std::ofstream(game/"data"/"hello.txt",std::ios::binary)<<"hello vita";
 vita_hle_io_init(game.c_str(),data.c_str());
 constexpr uint32_t PATH=BASE+0x100,BUFFER=BASE+0x200,STAT=BASE+0x400;
 guest_string(PATH,"app0:/data/hello.txt");
 r0=PATH;r1=1;r2=0;vita_hle_sceIoOpen();int fd=static_cast<int>(r0);assert(fd>0);
 r0=fd;r1=BUFFER;r2=10;vita_hle_sceIoRead();assert(r0==10);
 assert(memcmp(vita_mem_ptr(BUFFER,10),"hello vita",10)==0);
 r0=fd;r1=0;r2=SEEK_SET;vita_hle_sceIoLseek32();assert(r0==0);
 r0=fd;vita_hle_sceIoClose();assert(r0==0);
 guest_string(PATH,"ux0:/data/PCSE00120/save.bin");
 r0=PATH;r1=2|0x200|0x400;r2=0666;vita_hle_sceIoOpen();fd=static_cast<int>(r0);assert(fd>0);
 memcpy(vita_mem_ptr(BUFFER,4),"save",4);
 r0=fd;r1=BUFFER;r2=4;vita_hle_sceIoWrite();assert(r0==4);
 r0=fd;vita_hle_sceIoClose();assert(r0==0);
 r0=PATH;r1=STAT;vita_hle_sceIoGetstat();assert(r0==0);
 uint64_t size=0;memcpy(&size,vita_mem_ptr(STAT+8,8),8);assert(size==4);
 guest_string(PATH,"app0:/data");
 r0=PATH;vita_hle_sceIoDopen();int dirfd=static_cast<int>(r0);assert(dirfd>0);
 bool found=false;
 for(int i=0;i<16&&!found;i++){
  r0=static_cast<uint32_t>(dirfd);r1=STAT;vita_hle_sceIoDread();
  if(r0==0) break;
  assert(r0==1);
  char name[256]={0};memcpy(name,vita_mem_ptr(STAT+0x58,256),256);
  if(strcmp(name,"hello.txt")==0)found=true;
 }
 assert(found);r0=static_cast<uint32_t>(dirfd);vita_hle_sceIoDclose();assert(r0==0);
 guest_string(PATH,"ux0:/data/PCSE00120/subdir");
 r0=PATH;r1=0777;vita_hle_sceIoMkdir();assert(r0==0);
 guest_string(PATH,"ux0:/data/PCSE00120/save.bin");
 r0=PATH;r1=3;r2=0;vita_hle_sceIoOpen();fd=static_cast<int>(r0);assert(fd>0);
 r0=static_cast<uint32_t>(fd);vita_hle_sceIoSyncByFd();assert(r0==0);
 r0=static_cast<uint32_t>(fd);vita_hle_sceIoClose();assert(r0==0);
 guest_string(PATH,"ux0:/data/PCSE00120/subdir");
 r0=PATH;r1=STAT;vita_hle_sceIoGetstat();assert(r0==0);
 uint32_t mode=0;memcpy(&mode,vita_mem_ptr(STAT,4),4);assert((mode&0010000u)!=0);
 uint16_t year=0;memcpy(&year,vita_mem_ptr(STAT+16,2),2);assert(year>=2025);
 guest_string(PATH,"ux0:/data/PCSE00120/save.bin");
 guest_string(PATH+0x80,"ux0:/data/PCSE00120/save-renamed.bin");
 r0=PATH;r1=PATH+0x80;vita_hle_sceIoRename();assert(r0==0);
 r0=PATH+0x80;vita_hle_sceIoRemove();assert(r0==0);
 guest_string(PATH,"ux0:/data/PCSE00120/subdir");
 r0=PATH;vita_hle_sceIoRmdir();assert(r0==0);
 guest_string(PATH,"app0:/data/hello.txt");
 r0=PATH;r1=1;r2=0;vita_hle_sceIoOpen();fd=static_cast<int>(r0);assert(fd>0);
 r0=static_cast<uint32_t>(fd);r1=STAT;vita_hle_sceIoGetstatByFd();assert(r0==0);
 r0=static_cast<uint32_t>(fd);vita_hle_sceIoClose();assert(r0==0);
 guest_string(PATH,"cache0:/cache.bin");
 r0=PATH;r1=2|0x200|0x400;r2=0666;vita_hle_sceIoOpen();fd=static_cast<int>(r0);assert(fd>0);
 r0=static_cast<uint32_t>(fd);vita_hle_sceIoClose();assert(r0==0);
 guest_string(PATH,"app0:/../outside");
 r0=PATH;r1=1;r2=0;vita_hle_sceIoOpen();assert((r0&0xffff0000u)==0x80010000u&&(r0&0xffffu)==EACCES);
 guest_string(PATH,"app0:/data/hello.txt");
 r0=PATH;r1=2;r2=0;vita_hle_sceIoOpen();assert((r0&0xffff0000u)==0x80010000u&&(r0&0xffffu)==EROFS);
 std::filesystem::remove_all(base);
 puts("PASS: Vita app0/ux0 file open, read, write, seek, stat and path sandbox.");
 return 0;
}
