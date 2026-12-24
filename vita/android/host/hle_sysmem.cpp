#include <stdint.h>
#include <string.h>
extern "C" {
#include "vitarecomp/cpu.h"
#include "vitarecomp/mem.h"
#include "vitarecomp/hle.h"
}
#define SYSMEM_ERROR ((uint32_t)-1)
#define MAX_MEMBLOCKS 128u
#define DEFAULT_ALIGNMENT 0x1000u
#define MAX_ALIGNMENT 0x100000u
#define MEMBLOCK_USER_MAIN_RW 0x0C20D060u
#define MEMORY_TYPE_NORMAL 0xD0u
#define MEMORY_ACCESS_RW 0x06u
extern "C" void vita_hle_malloc(void);

struct GuestMemBlock {
    bool used;
    int id;
    uint32_t base;
    uint32_t rawBase;
    uint32_t size;
    uint32_t type;
};
static GuestMemBlock g_memblocks[MAX_MEMBLOCKS]={};
static int g_nextMemBlockId=0x500;

static GuestMemBlock* findMemBlock(uint32_t id) {
    for(auto& block:g_memblocks)if(block.used&&block.id==static_cast<int>(id))return &block;
    return nullptr;
}
static GuestMemBlock* findMemBlockRange(uint32_t address,uint32_t size) {
    uint64_t end=static_cast<uint64_t>(address)+size;
    for(auto& block:g_memblocks) {
        if(!block.used)continue;
        uint64_t blockEnd=static_cast<uint64_t>(block.base)+block.size;
        if(address>=block.base&&end<=blockEnd)return &block;
    }
    return nullptr;
}
static uint32_t allocateGuestRange(uint32_t size,uint32_t alignment,uint32_t* rawOut) {
    if(size==0||alignment<16u||alignment>MAX_ALIGNMENT||(alignment&(alignment-1u))!=0)return 0;
    uint64_t request=static_cast<uint64_t>(size)+alignment-1u;
    if(request>0xFFFFFFFFull)return 0;
    uint32_t savedR0=r0;
    r0=static_cast<uint32_t>(request);
    vita_hle_malloc();
    uint32_t raw=r0;
    r0=savedR0;
    if(raw==0)return 0;
    uint32_t aligned=(raw+alignment-1u)&~(alignment-1u);
    if(static_cast<uint64_t>(aligned)+size>0xFFFFFFFFull)return 0;
    if(rawOut)*rawOut=raw;
    return aligned;
}
static uint32_t createMemBlock(uint32_t type,uint32_t size,uint32_t alignment) {
    GuestMemBlock* slot=nullptr;
    for(auto& block:g_memblocks)if(!block.used){slot=&block;break;}
    if(!slot)return SYSMEM_ERROR;
    uint32_t raw=0;
    uint32_t base=allocateGuestRange(size,alignment,&raw);
    if(base==0)return SYSMEM_ERROR;
    slot->used=true;
    slot->id=g_nextMemBlockId++;
    if(g_nextMemBlockId<0x500)g_nextMemBlockId=0x500;
    slot->base=base;slot->rawBase=raw;slot->size=size;slot->type=type;
    return static_cast<uint32_t>(slot->id);
}
static uint32_t freeGuestBytes() {
    uint32_t total=vita_heap_size(),used=vita_heap_used();
    return used<total?total-used:0;
}
static void writeMemBlockInfo(uint32_t address,GuestMemBlock* block) {
    if(!address||!block)return;
    vita_write32(address,0x18u);
    vita_write32(address+4u,block->base);
    vita_write32(address+8u,block->size);
    vita_write32(address+12u,MEMORY_TYPE_NORMAL);
    vita_write32(address+16u,MEMORY_ACCESS_RW);
    vita_write32(address+20u,block->type);
}

extern "C" void vita_hle_sceKernelAllocMemBlock(void) {
    uint32_t type=r1,size=r2,alignment=DEFAULT_ALIGNMENT,opt=r3;
    if(opt) {
        uint32_t requested=vita_read32(opt+8u);
        if(requested)alignment=requested;
    }
    r0=createMemBlock(type,size,alignment);
}
extern "C" void vita_hle_sceKernelFreeMemBlock(void) {
    GuestMemBlock* block=findMemBlock(r0);
    if(!block){r0=SYSMEM_ERROR;return;}
    block->used=false;r0=0;
}
extern "C" void vita_hle_sceKernelGetMemBlockBase(void) {
    GuestMemBlock* block=findMemBlock(r0);
    if(!block||r1==0){r0=SYSMEM_ERROR;return;}
    vita_write32(r1,block->base);r0=0;
}
extern "C" void vita_hle_sceKernelFindMemBlockByAddr(void) {
    GuestMemBlock* block=findMemBlockRange(r0,r1);
    r0=block?static_cast<uint32_t>(block->id):SYSMEM_ERROR;
}
extern "C" void vita_hle_sceKernelGetMemBlockInfoByAddr(void) {
    GuestMemBlock* block=findMemBlockRange(r0,1u);
    if(!block||r1==0){r0=SYSMEM_ERROR;return;}
    writeMemBlockInfo(r1,block);r0=0;
}
extern "C" void vita_hle_sceKernelGetMemBlockInfoByRange(void) {
    GuestMemBlock* block=findMemBlockRange(r0,r1);
    if(!block||r2==0){r0=SYSMEM_ERROR;return;}
    writeMemBlockInfo(r2,block);r0=0;
}
extern "C" void vita_hle_sceKernelAllocMemBlockForVM(void) {
    r0=createMemBlock(MEMBLOCK_USER_MAIN_RW,r1,DEFAULT_ALIGNMENT);
}
extern "C" void vita_hle_sceKernelFreeMemBlockForVM(void) {
    vita_hle_sceKernelFreeMemBlock();
}
extern "C" void vita_hle_sceKernelAllocUnmapMemBlock(void) {
    r0=createMemBlock(MEMBLOCK_USER_MAIN_RW,r1,0x100000u);
}
extern "C" void vita_hle_sceKernelGetFreeMemorySize(void) {
    uint32_t info=r0;if(!info){r0=SYSMEM_ERROR;return;}
    vita_write32(info,0x10u);
    vita_write32(info+4u,freeGuestBytes());
    vita_write32(info+8u,0);
    vita_write32(info+12u,0);
    r0=0;
}
extern "C" void vita_hle_sceKernelGetSubbudgetInfo(void) {
    uint32_t info=r1;if(!info){r0=SYSMEM_ERROR;return;}
    vita_write32(info,0x0Cu);
    vita_write32(info+4u,vita_heap_size());
    vita_write32(info+8u,freeGuestBytes());
    r0=0;
}
extern "C" void vita_hle_sceKernelSyncVMDomain(void){r0=findMemBlock(r0)?0:SYSMEM_ERROR;}
extern "C" void vita_hle_sceKernelOpenVMDomain(void){r0=0;}
extern "C" void vita_hle_sceKernelCloseVMDomain(void){r0=0;}
extern "C" void vita_hle_sceKernelOpenMemBlock(void){r0=SYSMEM_ERROR;}
extern "C" void vita_hle_sceKernelCloseMemBlock(void){vita_hle_sceKernelFreeMemBlock();}
extern "C" void vita_hle_sceKernelGetModel(void){r0=0;}
extern "C" void vita_hle_sceKernelGetModelForCDialog(void){r0=0;}
extern "C" void vita_hle_sceKernelIsPSVitaTV(void){r0=0;}
extern "C" void vita_hle_sceKernelCheckModelCapability(void){r0=0;}

/** Host-side regression for memblock allocation, base lookup, range lookup and info. */
extern "C" int vita_hle_sysmem_smoke(void) {
    if(vita_mem_init(0x82000000u,0x20000u)!=0)return -1;
    vita_heap_init(0x82001000u,0x10000u);
    const uint32_t opt=0x82000040u,out=0x82000060u,info=0x82000080u;
    vita_write32(opt,0x40u);vita_write32(opt+4u,0);vita_write32(opt+8u,0x1000u);
    r0=0x82000020u;r1=MEMBLOCK_USER_MAIN_RW;r2=0x4000u;r3=opt;
    vita_hle_sceKernelAllocMemBlock();
    uint32_t id=r0;
    if(id<0x500u){vita_mem_free();return -1;}
    r0=id;r1=out;vita_hle_sceKernelGetMemBlockBase();
    uint32_t base=vita_read32(out);
    if(r0!=0||base==0||(base&0xFFFu)!=0){vita_mem_free();return -1;}
    r0=base;r1=0x100u;vita_hle_sceKernelFindMemBlockByAddr();
    if(r0!=id){vita_mem_free();return -1;}
    r0=base;r1=info;vita_hle_sceKernelGetMemBlockInfoByAddr();
    if(r0!=0||vita_read32(info+4u)!=base||vita_read32(info+8u)!=0x4000u){vita_mem_free();return -1;}
    r0=id;vita_hle_sceKernelFreeMemBlock();
    if(r0!=0){vita_mem_free();return -1;}
    r0=base;r1=0x100u;vita_hle_sceKernelFindMemBlockByAddr();
    int ok=(r0==SYSMEM_ERROR);
    vita_mem_free();
    return ok?0:-1;
}
