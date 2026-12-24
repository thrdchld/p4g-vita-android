#include <cstdio>
#include <cstdint>
#include <cstring>
extern "C" {
#include "vitarecomp/cpu.h"
#include "vitarecomp/vfp.h"
#include "vitarecomp/mem.h"
#include "vitarecomp/dispatch.h"
#include "vitarecomp/hle.h"
uint32_t r0=0,r1=0,r2=0,r3=0,r4=0,r5=0,r6=0,r7=0;
uint32_t r8=0,r9=0,r10=0,r11=0,r12=0,sp=0,lr=0;
int flag_n=0,flag_z=0,flag_c=0,flag_v=0;
vfp_reg vfp_s[32]={};
int fpscr_n=0,fpscr_z=0,fpscr_c=0,fpscr_v=0;
uint32_t vita_mem_bad_access=0;
}
static uint8_t guestMemory[0x120000];
static uint32_t guestBase=0,guestSize=0,heapBase=0,heapSize=0,heapUsed=0;

extern "C" int vita_mem_init(uint32_t base,size_t size) {
    if(size>sizeof(guestMemory))return -1;
    guestBase=base;guestSize=static_cast<uint32_t>(size);
    memset(guestMemory,0,sizeof(guestMemory));return 0;
}
extern "C" void vita_mem_free(void){guestBase=guestSize=0;}
extern "C" void* vita_mem_ptr(uint32_t addr,uint32_t len) {
    if(addr<guestBase||len>guestSize||addr-guestBase>guestSize-len)return nullptr;
    return guestMemory+(addr-guestBase);
}
extern "C" uint32_t vita_mem_avail(uint32_t addr) {
    if(addr<guestBase||addr-guestBase>=guestSize)return 0;
    return guestSize-(addr-guestBase);
}
extern "C" uint8_t vita_read8(uint32_t addr) {
    void* p=vita_mem_ptr(addr,1);return p?*static_cast<uint8_t*>(p):0;
}
extern "C" void vita_write8(uint32_t addr,uint8_t value) {
    void* p=vita_mem_ptr(addr,1);if(p)*static_cast<uint8_t*>(p)=value;
}
extern "C" uint32_t vita_read32(uint32_t addr) {
    void* p=vita_mem_ptr(addr,4);uint32_t v=0;if(p)memcpy(&v,p,4);return v;
}
extern "C" void vita_write32(uint32_t addr,uint32_t value) {
    void* p=vita_mem_ptr(addr,4);if(p)memcpy(p,&value,4);
}
extern "C" void vita_heap_init(uint32_t base,uint32_t size){heapBase=base;heapSize=size;heapUsed=16;}
extern "C" uint32_t vita_heap_used(void){return heapUsed;}
extern "C" uint32_t vita_heap_size(void){return heapSize;}
extern "C" void vita_hle_malloc(void) {
    uint32_t size=(r0+15u)&~15u;
    if(size==0||size>heapSize||heapUsed>heapSize-size){r0=0;return;}
    r0=heapBase+heapUsed;heapUsed+=size;
}
extern "C" void vita_hle_sceKernelSignalSema(void);
extern "C" void vita_dispatch(uint32_t,uint32_t address) {
    if((address&~1u)==0x81000084u) {
        uint32_t semaId=r1;
        r0=semaId;r1=1;vita_hle_sceKernelSignalSema();r0=42u;
    } else {
        r0=((address&~1u)==0x81000080u)?42u:0u;
    }
}
extern "C" uint32_t vita_dispatch_hits(void){return 0;}
extern "C" uint32_t vita_dispatch_misses(void){return 0;}

extern "C" int vita_hle_thread_smoke(uint32_t entry);
extern "C" int vita_hle_thread_sync_smoke(uint32_t entry);
extern "C" int vita_hle_sysmem_smoke(void);

int main() {
    const int rc=vita_hle_thread_smoke(0x81000080u);
    if(rc!=0) {
        std::fprintf(stderr,"FAIL: thread HLE smoke returned %d\n",rc);
        return 1;
    }
    const int syncRc=vita_hle_thread_sync_smoke(0x81000084u);
    if(syncRc!=0) {
        std::fprintf(stderr,"FAIL: thread/semaphore HLE smoke returned %d\\n",syncRc);
        return 1;
    }
    const int sysmemRc=vita_hle_sysmem_smoke();
    if(sysmemRc!=0) {
        std::fprintf(stderr,"FAIL: SceSysmem HLE smoke returned %d\\n",sysmemRc);
        return 1;
    }
    std::puts("PASS: Vita thread, semaphore and SceSysmem memory-block HLE.");
    return 0;
}
