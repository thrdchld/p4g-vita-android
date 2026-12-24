#include <stdint.h>
#include <string.h>
extern "C" {
#include "vitarecomp/cpu.h"
#include "vitarecomp/mem.h"
#include "vitarecomp/hle.h"
}
#define SYSMEM_ERROR ((uint32_t)-1)
#define MAX_MEMBLOCKS 128u
#define MAX_FREE_RANGES 256u
#define DEFAULT_ALIGNMENT 0x1000u
#define MAX_ALIGNMENT 0x100000u
#define MEMBLOCK_USER_MAIN_RW 0x0C20D060u
#define MEMORY_TYPE_NORMAL 0xD0u
#define MEMORY_ACCESS_RW 0x06u
#define MAX_ARENA_BYTES (192u*1024u*1024u)
#define MAX_HEAP_RESERVE (32u*1024u*1024u)
extern "C" void vita_hle_malloc(void);

struct GuestMemBlock {
    bool used;
    int id;
    uint32_t base;
    uint32_t offset;
    uint32_t size;
    uint32_t type;
};
struct FreeRange { bool used; uint32_t offset,size; };
static GuestMemBlock g_memblocks[MAX_MEMBLOCKS]={};
static FreeRange g_freeRanges[MAX_FREE_RANGES]={};
static int g_nextMemBlockId=0x500;
static uint32_t g_arenaBase=0,g_arenaSize=0;
static bool g_arenaReady=false;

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
static uint32_t arenaFreeBytes() {
    uint32_t total=0;
    for(const auto& range:g_freeRanges)if(range.used)total+=range.size;
    return total;
}
static bool ensureArena() {
    if(g_arenaReady)return true;
    uint32_t total=vita_heap_size(),used=vita_heap_used();
    uint32_t available=used<total?total-used:0;
    uint32_t reserve=available/4u;
    if(reserve>MAX_HEAP_RESERVE)reserve=MAX_HEAP_RESERVE;
    if(available<=reserve+0x1000u)return false;
    uint32_t arenaSize=available-reserve;
    if(arenaSize>MAX_ARENA_BYTES)arenaSize=MAX_ARENA_BYTES;
    arenaSize&=~0xFFFu;
    if(arenaSize<0x1000u)return false;
    uint32_t savedR0=r0;r0=arenaSize;vita_hle_malloc();uint32_t base=r0;r0=savedR0;
    if(base==0)return false;
    g_arenaBase=base;g_arenaSize=arenaSize;
    g_freeRanges[0]={true,0,arenaSize};g_arenaReady=true;
    return true;
}
static bool addFreeRange(uint32_t offset,uint32_t size) {
    if(size==0)return true;
    FreeRange* slot=nullptr;
    for(auto& range:g_freeRanges)if(!range.used){slot=&range;break;}
    if(!slot)return false;
    *slot={true,offset,size};
    bool merged=true;
    while(merged) {
        merged=false;
        for(unsigned i=0;i<MAX_FREE_RANGES&&!merged;i++) {
            if(!g_freeRanges[i].used)continue;
            for(unsigned j=i+1;j<MAX_FREE_RANGES;j++) {
                if(!g_freeRanges[j].used)continue;
                FreeRange& a=g_freeRanges[i];FreeRange& b=g_freeRanges[j];
                if(static_cast<uint64_t>(a.offset)+a.size==b.offset) {
                    a.size+=b.size;b.used=false;merged=true;break;
                }
                if(static_cast<uint64_t>(b.offset)+b.size==a.offset) {
                    a.offset=b.offset;a.size+=b.size;b.used=false;merged=true;break;
                }
            }
        }
    }
    return true;
}
static bool allocateArenaRange(uint32_t size,uint32_t alignment,uint32_t* baseOut,uint32_t* offsetOut) {
    if(!ensureArena()||size==0||alignment<16u||alignment>MAX_ALIGNMENT||(alignment&(alignment-1u))!=0)return false;
    for(unsigned i=0;i<MAX_FREE_RANGES;i++) {
        FreeRange& range=g_freeRanges[i];if(!range.used)continue;
        uint64_t rangeBase=static_cast<uint64_t>(g_arenaBase)+range.offset;
        uint64_t aligned=(rangeBase+alignment-1u)&~static_cast<uint64_t>(alignment-1u);
        uint32_t prefix=static_cast<uint32_t>(aligned-rangeBase);
        uint64_t needed64=static_cast<uint64_t>(prefix)+size;
        if(needed64>range.size)continue;
        uint32_t needed=static_cast<uint32_t>(needed64);
        uint32_t suffix=range.size-needed;
        if(prefix&&suffix) {
            FreeRange* extra=nullptr;
            for(auto& candidate:g_freeRanges)if(!candidate.used){extra=&candidate;break;}
            if(!extra)continue;
            *extra={true,range.offset+needed,suffix};
            range.size=prefix;
        } else if(prefix) {
            range.size=prefix;
        } else if(suffix) {
            range.offset+=needed;range.size=suffix;
        } else {
            range.used=false;
        }
        *baseOut=static_cast<uint32_t>(aligned);
        *offsetOut=static_cast<uint32_t>(aligned-g_arenaBase);
        return true;
    }
    return false;
}
static uint32_t createMemBlock(uint32_t type,uint32_t size,uint32_t alignment) {
    if(size==0||size>0xFFFFF000u)return SYSMEM_ERROR;
    size=(size+0xFFFu)&~0xFFFu;
    GuestMemBlock* slot=nullptr;
    for(auto& block:g_memblocks)if(!block.used){slot=&block;break;}
    if(!slot)return SYSMEM_ERROR;
    uint32_t base=0,offset=0;
    if(!allocateArenaRange(size,alignment,&base,&offset))return SYSMEM_ERROR;
    slot->used=true;slot->id=g_nextMemBlockId++;
    if(g_nextMemBlockId<0x500)g_nextMemBlockId=0x500;
    slot->base=base;slot->offset=offset;slot->size=size;slot->type=type;
    return static_cast<uint32_t>(slot->id);
}
static uint32_t freeGuestBytes() {
    uint32_t total=vita_heap_size(),used=vita_heap_used();
    uint32_t heapFree=used<total?total-used:0;
    return heapFree+arenaFreeBytes();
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

extern "C" void vita_hle_sysmem_reset(void) {
    memset(g_memblocks,0,sizeof(g_memblocks));
    memset(g_freeRanges,0,sizeof(g_freeRanges));
    g_arenaBase=0;g_arenaSize=0;g_arenaReady=false;g_nextMemBlockId=0x500;
}
extern "C" void vita_hle_sceKernelAllocMemBlock(void) {
    uint32_t type=r1,size=r2,alignment=DEFAULT_ALIGNMENT,opt=r3;
    if(opt) {
        uint32_t attr=vita_read32(opt+4u);
        if(attr&0x4u) {
            uint32_t requested=vita_read32(opt+8u);
            if(requested)alignment=requested;
        }
    }
    r0=createMemBlock(type,size,alignment);
}
extern "C" void vita_hle_sceKernelFreeMemBlock(void) {
    GuestMemBlock* block=findMemBlock(r0);
    if(!block||!addFreeRange(block->offset,block->size)){r0=SYSMEM_ERROR;return;}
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
extern "C" void vita_hle_sceKernelFreeMemBlockForVM(void){vita_hle_sceKernelFreeMemBlock();}
extern "C" void vita_hle_sceKernelAllocUnmapMemBlock(void) {
    uint32_t size=r1;
    if(size==0||size>0xFFFFFFFFu-0xFFFFFu){r0=SYSMEM_ERROR;return;}
    size=(size+0xFFFFFu)&~0xFFFFFu;
    r0=createMemBlock(MEMBLOCK_USER_MAIN_RW,size,0x100000u);
}
extern "C" void vita_hle_sceKernelGetFreeMemorySize(void) {
    uint32_t info=r0;if(!info){r0=SYSMEM_ERROR;return;}
    vita_write32(info,0x10u);vita_write32(info+4u,freeGuestBytes());
    vita_write32(info+8u,0);vita_write32(info+12u,0);r0=0;
}
extern "C" void vita_hle_sceKernelGetSubbudgetInfo(void) {
    uint32_t info=r1;if(!info){r0=SYSMEM_ERROR;return;}
    vita_write32(info,0x0Cu);vita_write32(info+4u,vita_heap_size());
    vita_write32(info+8u,freeGuestBytes());r0=0;
}
extern "C" void vita_hle_sceKernelSyncVMDomain(void){r0=findMemBlock(r0)?0:SYSMEM_ERROR;}
extern "C" void vita_hle_sceKernelOpenVMDomain(void){r0=0;}
extern "C" void vita_hle_sceKernelCloseVMDomain(void){r0=0;}
extern "C" void vita_hle_sceKernelOpenMemBlock(void){r0=SYSMEM_ERROR;}
extern "C" void vita_hle_sceKernelCloseMemBlock(void){vita_hle_sceKernelFreeMemBlock();}
extern "C" void vita_hle_sceKernelGetModel(void){r0=0x10000u;}
extern "C" void vita_hle_sceKernelGetModelForCDialog(void){r0=0x10000u;}
extern "C" void vita_hle_sceKernelIsPSVitaTV(void){r0=0;}
extern "C" void vita_hle_sceKernelCheckModelCapability(void){r0=0;}

/** Host-side regression for allocation, alignment, range lookup and reuse. */
extern "C" int vita_hle_sysmem_smoke(void) {
    vita_hle_sysmem_reset();
    if(vita_mem_init(0x82000000u,0x20000u)!=0)return -1;
    vita_heap_init(0x82001000u,0x10000u);
    const uint32_t opt=0x82000040u,out=0x82000060u,info=0x82000080u,freeInfo=0x820000A0u;
    vita_write32(opt,0x40u);vita_write32(opt+4u,0x4u);vita_write32(opt+8u,0x1000u);
    r0=freeInfo;vita_hle_sceKernelGetFreeMemorySize();uint32_t freeBefore=vita_read32(freeInfo+4u);
    r0=0x82000020u;r1=MEMBLOCK_USER_MAIN_RW;r2=0x4000u;r3=opt;
    vita_hle_sceKernelAllocMemBlock();uint32_t id=r0;
    if(id<0x500u){vita_mem_free();vita_hle_sysmem_reset();return -1;}
    r0=freeInfo;vita_hle_sceKernelGetFreeMemorySize();uint32_t freeAllocated=vita_read32(freeInfo+4u);
    r0=id;r1=out;vita_hle_sceKernelGetMemBlockBase();uint32_t base=vita_read32(out);
    if(r0!=0||base==0||(base&0xFFFu)!=0){vita_mem_free();vita_hle_sysmem_reset();return -1;}
    r0=base;r1=0x100u;vita_hle_sceKernelFindMemBlockByAddr();
    if(r0!=id){vita_mem_free();vita_hle_sysmem_reset();return -1;}
    r0=base;r1=info;vita_hle_sceKernelGetMemBlockInfoByAddr();
    if(r0!=0||vita_read32(info+4u)!=base||vita_read32(info+8u)!=0x4000u){vita_mem_free();vita_hle_sysmem_reset();return -1;}
    r0=id;vita_hle_sceKernelFreeMemBlock();
    if(r0!=0){vita_mem_free();vita_hle_sysmem_reset();return -1;}
    r0=freeInfo;vita_hle_sceKernelGetFreeMemorySize();uint32_t freeAfter=vita_read32(freeInfo+4u);
    r0=base;r1=0x100u;vita_hle_sceKernelFindMemBlockByAddr();bool noLongerFound=r0==SYSMEM_ERROR;
    r0=0x82000020u;r1=MEMBLOCK_USER_MAIN_RW;r2=0x4000u;r3=opt;
    vita_hle_sceKernelAllocMemBlock();uint32_t reusedId=r0;
    r0=reusedId;r1=out;vita_hle_sceKernelGetMemBlockBase();uint32_t reusedBase=vita_read32(out);
    r0=reusedId;vita_hle_sceKernelFreeMemBlock();
    r0=freeInfo;vita_hle_sceKernelGetFreeMemorySize();uint32_t freeAfterReuse=vita_read32(freeInfo+4u);
    vita_mem_free();vita_hle_sysmem_reset();
    return freeAllocated<freeBefore&&freeAfter==freeBefore&&noLongerFound&&
        reusedId>=0x500u&&reusedBase==base&&freeAfterReuse==freeBefore?0:-1;
}
