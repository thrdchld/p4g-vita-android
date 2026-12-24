#include <android/log.h>
#include <pthread.h>
#include <time.h>
#include <errno.h>
#include <stdint.h>
#include <string.h>
extern "C" {
#include "vitarecomp/cpu.h"
#include "vitarecomp/vfp.h"
#include "vitarecomp/mem.h"
#include "vitarecomp/dispatch.h"
#include "vitarecomp/hle.h"
}

#define HLE_TAG "VitaThreadHLE"
#define HLE_ERROR ((uint32_t)-1)
#define MAX_GUEST_THREADS 32u
#define DEFAULT_STACK_SIZE 0x10000u
#define MIN_STACK_SIZE 0x1000u
#define MAX_STACK_SIZE 0x01000000u
extern "C" void vita_hle_malloc(void);

struct GuestCpuContext {
    uint32_t r[13], sp, lr;
    int flagN, flagZ, flagC, flagV;
    vfp_reg vfp[32];
    int fpscrN, fpscrZ, fpscrC, fpscrV;
};
struct GuestThread {
    bool used, mainThread, started, finished;
    int id, priority;
    uint32_t entry, stackBase, stackSize, argLength, argPointer;
    int exitStatus;
    pthread_t hostThread;
    pthread_mutex_t mutex;
    pthread_cond_t condition;
    GuestCpuContext context;
};

static pthread_mutex_t g_guestExecutionMutex=PTHREAD_MUTEX_INITIALIZER;
static GuestThread g_mainThread={};
static GuestThread g_threads[MAX_GUEST_THREADS]={};
static int g_nextThreadId=0x100;
static bool g_mainSyncInitialized=false;
static thread_local GuestThread* g_currentThread=nullptr;

static void saveContext(GuestCpuContext* c) {
    c->r[0]=r0;c->r[1]=r1;c->r[2]=r2;c->r[3]=r3;c->r[4]=r4;c->r[5]=r5;c->r[6]=r6;c->r[7]=r7;
    c->r[8]=r8;c->r[9]=r9;c->r[10]=r10;c->r[11]=r11;c->r[12]=r12;c->sp=sp;c->lr=lr;
    c->flagN=flag_n;c->flagZ=flag_z;c->flagC=flag_c;c->flagV=flag_v;
    memcpy(c->vfp,vfp_s,sizeof(c->vfp));
    c->fpscrN=fpscr_n;c->fpscrZ=fpscr_z;c->fpscrC=fpscr_c;c->fpscrV=fpscr_v;
}
static void restoreContext(const GuestCpuContext* c) {
    r0=c->r[0];r1=c->r[1];r2=c->r[2];r3=c->r[3];r4=c->r[4];r5=c->r[5];r6=c->r[6];r7=c->r[7];
    r8=c->r[8];r9=c->r[9];r10=c->r[10];r11=c->r[11];r12=c->r[12];sp=c->sp;lr=c->lr;
    flag_n=c->flagN;flag_z=c->flagZ;flag_c=c->flagC;flag_v=c->flagV;
    memcpy(vfp_s,c->vfp,sizeof(c->vfp));
    fpscr_n=c->fpscrN;fpscr_z=c->fpscrZ;fpscr_c=c->fpscrC;fpscr_v=c->fpscrV;
}
static GuestThread* findThread(uint32_t id) {
    if(g_mainThread.used&&g_mainThread.id==static_cast<int>(id))return &g_mainThread;
    for(unsigned i=0;i<MAX_GUEST_THREADS;i++)if(g_threads[i].used&&g_threads[i].id==static_cast<int>(id))return &g_threads[i];
    return nullptr;
}
static GuestThread* allocateThread() {
    for(unsigned i=0;i<MAX_GUEST_THREADS;i++){
        GuestThread* t=&g_threads[i];if(t->used)continue;memset(t,0,sizeof(*t));
        if(pthread_mutex_init(&t->mutex,nullptr)!=0)return nullptr;
        if(pthread_cond_init(&t->condition,nullptr)!=0){pthread_mutex_destroy(&t->mutex);return nullptr;}
        t->used=true;t->id=g_nextThreadId++;if(g_nextThreadId<0x100)g_nextThreadId=0x100;return t;
    }return nullptr;
}
static void finishThread(GuestThread* t,int status) {
    pthread_mutex_lock(&t->mutex);
    if(!t->finished){t->exitStatus=status;t->finished=true;pthread_cond_broadcast(&t->condition);}
    pthread_mutex_unlock(&t->mutex);
}
static void* guestThreadMain(void* opaque) {
    GuestThread* t=static_cast<GuestThread*>(opaque);
    pthread_mutex_lock(&g_guestExecutionMutex);g_currentThread=t;restoreContext(&t->context);
    r0=t->argLength;r1=t->argPointer;r2=0;r3=0;
    __android_log_print(ANDROID_LOG_INFO,HLE_TAG,"THREAD_START id=%d entry=0x%08X stack=0x%08X+%u",t->id,t->entry,t->stackBase,t->stackSize);
    vita_dispatch(0,t->entry);
    int status=static_cast<int>(r0);saveContext(&t->context);pthread_mutex_unlock(&g_guestExecutionMutex);
    finishThread(t,status);__android_log_print(ANDROID_LOG_INFO,HLE_TAG,"THREAD_EXIT id=%d status=%d",t->id,status);
    g_currentThread=nullptr;return nullptr;
}
static uint32_t createThread(uint32_t entry,int priority,uint32_t stackSize) {
    if(entry==0)return HLE_ERROR;if(stackSize<MIN_STACK_SIZE)stackSize=DEFAULT_STACK_SIZE;
    if(stackSize>MAX_STACK_SIZE)return HLE_ERROR;stackSize=(stackSize+15u)&~15u;
    uint32_t savedR0=r0;r0=stackSize;vita_hle_malloc();uint32_t stackBase=r0;r0=savedR0;
    if(stackBase==0||static_cast<uint64_t>(stackBase)+stackSize>0xFFFFFFFFull)return HLE_ERROR;
    GuestThread* t=allocateThread();if(!t)return HLE_ERROR;
    t->entry=entry;t->priority=priority;t->stackBase=stackBase;t->stackSize=stackSize;
    memset(&t->context,0,sizeof(t->context));t->context.sp=(stackBase+stackSize-16u)&~0xFu;t->context.lr=0;
    __android_log_print(ANDROID_LOG_INFO,HLE_TAG,"THREAD_CREATE id=%d entry=0x%08X stack=0x%08X+%u priority=0x%X",t->id,entry,stackBase,stackSize,priority);
    return static_cast<uint32_t>(t->id);
}
static bool waitForThread(GuestThread* target,bool hasTimeout,uint32_t timeoutUs) {
    GuestCpuContext caller;saveContext(&caller);pthread_mutex_unlock(&g_guestExecutionMutex);
    pthread_mutex_lock(&target->mutex);int waitResult=0;
    if(hasTimeout&&timeoutUs==0&&!target->finished)waitResult=ETIMEDOUT;
    else if(hasTimeout){
        timespec deadline{};clock_gettime(CLOCK_REALTIME,&deadline);
        uint64_t ns=static_cast<uint64_t>(deadline.tv_nsec)+static_cast<uint64_t>(timeoutUs)*1000ull;
        deadline.tv_sec+=static_cast<time_t>(ns/1000000000ull);deadline.tv_nsec=static_cast<long>(ns%1000000000ull);
        while(!target->finished&&waitResult==0)waitResult=pthread_cond_timedwait(&target->condition,&target->mutex,&deadline);
    }else while(!target->finished)pthread_cond_wait(&target->condition,&target->mutex);
    bool done=target->finished;pthread_mutex_unlock(&target->mutex);
    pthread_mutex_lock(&g_guestExecutionMutex);restoreContext(&caller);return done&&waitResult==0;
}
static void delayGuest(uint32_t delayUs) {
    if(!g_currentThread||delayUs==0)return;GuestCpuContext caller;saveContext(&caller);
    pthread_mutex_unlock(&g_guestExecutionMutex);timespec req{};
    req.tv_sec=delayUs/1000000u;req.tv_nsec=static_cast<long>(delayUs%1000000u)*1000L;
    while(nanosleep(&req,&req)!=0&&errno==EINTR){}
    pthread_mutex_lock(&g_guestExecutionMutex);restoreContext(&caller);
}
static uint64_t monotonicMicroseconds() {
    timespec ts{};clock_gettime(CLOCK_MONOTONIC,&ts);
    return static_cast<uint64_t>(ts.tv_sec)*1000000ull+static_cast<uint64_t>(ts.tv_nsec)/1000ull;
}

extern "C" void vita_hle_thread_enter_main(void) {
    pthread_mutex_lock(&g_guestExecutionMutex);
    if(!g_mainSyncInitialized){pthread_mutex_init(&g_mainThread.mutex,nullptr);pthread_cond_init(&g_mainThread.condition,nullptr);g_mainSyncInitialized=true;}
    g_mainThread.used=true;g_mainThread.mainThread=true;g_mainThread.started=true;g_mainThread.finished=false;
    g_mainThread.id=1;g_mainThread.priority=0x10000100;g_currentThread=&g_mainThread;saveContext(&g_mainThread.context);
}
extern "C" void vita_hle_thread_leave_main(void) {
    if(g_currentThread!=&g_mainThread)return;saveContext(&g_mainThread.context);
    finishThread(&g_mainThread,static_cast<int>(r0));g_currentThread=nullptr;pthread_mutex_unlock(&g_guestExecutionMutex);
}
extern "C" void vita_hle_sceKernelCreateThreadForUser(void) {
    uint32_t opt=r3,stackSize=opt?vita_read32(opt+4u):DEFAULT_STACK_SIZE;
    r0=createThread(r1,static_cast<int>(r2),stackSize);
}
extern "C" void vita_hle_sceKernelCreateThread(void) { r0=createThread(r1,static_cast<int>(r2),r3); }
extern "C" void vita_hle_sceKernelStartThread(void) {
    uint32_t id=r0,argLength=r1,argPointer=r2;GuestThread* t=findThread(id);
    if(!t||t->mainThread||t->started){r0=HLE_ERROR;return;}
    t->argLength=argLength;t->argPointer=argPointer;t->started=true;t->finished=false;
    int rc=pthread_create(&t->hostThread,nullptr,guestThreadMain,t);
    if(rc!=0){t->started=false;r0=HLE_ERROR;__android_log_print(ANDROID_LOG_ERROR,HLE_TAG,"THREAD_CREATE_HOST_FAILED id=%u rc=%d",id,rc);return;}r0=0;
}
extern "C" void vita_hle_sceKernelWaitThreadEnd(void) {
    uint32_t id=r0,statusPointer=r1,timeoutPointer=r2;GuestThread* t=findThread(id);
    if(!t||t==g_currentThread||!t->started){r0=HLE_ERROR;return;}
    bool done=waitForThread(t,timeoutPointer!=0,timeoutPointer?vita_read32(timeoutPointer):0);
    if(!done){r0=HLE_ERROR;return;}
    pthread_mutex_lock(&t->mutex);int status=t->exitStatus;pthread_mutex_unlock(&t->mutex);
    if(statusPointer)vita_write32(statusPointer,static_cast<uint32_t>(status));r0=0;
}
extern "C" void vita_hle_sceKernelWaitThreadEndCB(void){vita_hle_sceKernelWaitThreadEnd();}
extern "C" void vita_hle_sceKernelDeleteThread(void) {
    uint32_t id=r0;GuestThread* t=findThread(id);
    if(!t||t->mainThread||t==g_currentThread){r0=HLE_ERROR;return;}
    pthread_mutex_lock(&t->mutex);bool finished=t->finished;pthread_mutex_unlock(&t->mutex);
    if(!finished){r0=HLE_ERROR;return;}if(t->started)pthread_join(t->hostThread,nullptr);
    pthread_cond_destroy(&t->condition);pthread_mutex_destroy(&t->mutex);memset(t,0,sizeof(*t));r0=0;
}
extern "C" void vita_hle_sceKernelExitThread(void) {
    GuestThread* t=g_currentThread;int status=static_cast<int>(r0);
    if(!t||t->mainThread){r0=0;return;}finishThread(t,status);
    __android_log_print(ANDROID_LOG_INFO,HLE_TAG,"THREAD_EXIT_REQUEST id=%d status=%d",t->id,status);
    g_currentThread=nullptr;pthread_mutex_unlock(&g_guestExecutionMutex);pthread_exit(nullptr);
}
extern "C" void vita_hle_sceKernelExitDeleteThread(void){vita_hle_sceKernelExitThread();}
extern "C" void vita_hle_sceKernelDelayThread(void){uint32_t us=r0;delayGuest(us);r0=0;}
extern "C" void vita_hle_sceKernelDelayThreadCB(void){vita_hle_sceKernelDelayThread();}
extern "C" void vita_hle_sceKernelGetThreadId(void){r0=g_currentThread?static_cast<uint32_t>(g_currentThread->id):1u;}
extern "C" void vita_hle_sceKernelGetThreadCurrentPriority(void){r0=g_currentThread?static_cast<uint32_t>(g_currentThread->priority):0x10000100u;}
extern "C" void vita_hle_sceKernelGetThreadExitStatus(void) {
    uint32_t id=r0,pointer=r1;GuestThread* t=findThread(id);if(!t){r0=HLE_ERROR;return;}
    pthread_mutex_lock(&t->mutex);bool done=t->finished;int status=t->exitStatus;pthread_mutex_unlock(&t->mutex);
    if(!done){r0=HLE_ERROR;return;}if(pointer)vita_write32(pointer,static_cast<uint32_t>(status));r0=0;
}
extern "C" void vita_hle_sceKernelGetThreadStackFreeSize(void) {
    GuestThread* t=findThread(r0);if(!t){r0=HLE_ERROR;return;}
    r0=(t==g_currentThread&&sp>=t->stackBase)?sp-t->stackBase:t->stackSize;
}
extern "C" void vita_hle_sceKernelChangeThreadPriority(void) {
    GuestThread* t=findThread(r0);if(!t){r0=HLE_ERROR;return;}t->priority=static_cast<int>(r1);r0=0;
}
extern "C" void vita_hle_sceKernelCheckThreadStack(void){r0=0;}
extern "C" void vita_hle_sceKernelGetSystemTimeWide(void) {
    uint64_t now=monotonicMicroseconds();r0=static_cast<uint32_t>(now);r1=static_cast<uint32_t>(now>>32);
}
extern "C" void vita_hle_sceKernelGetSystemTimeLow(void){r0=static_cast<uint32_t>(monotonicMicroseconds());}
extern "C" void vita_hle_sceKernelGetProcessTimeWide(void){vita_hle_sceKernelGetSystemTimeWide();}
extern "C" void vita_hle_sceKernelGetProcessId(void){r0=1;}

/** CI-only real-thread smoke using a synthetic translated entry point. */
extern "C" int vita_hle_thread_smoke(uint32_t entry) {
    if(vita_mem_init(0x81000000u,0x20000u)!=0)return -1;
    vita_heap_init(0x81001000u,0x10000u);sp=0x8101FFF0u;vita_hle_thread_enter_main();
    const uint32_t opt=0x81000040u,status=0x81000060u;
    vita_write32(opt,0x18u);vita_write32(opt+4u,0x1000u);vita_write32(opt+8u,0);
    vita_write32(opt+12u,0);vita_write32(opt+16u,0);vita_write32(opt+20u,0);vita_write32(status,0);
    r0=0x81000020u;r1=entry;r2=0x10000100u;r3=opt;vita_hle_sceKernelCreateThreadForUser();
    uint32_t id=r0;if(id<0x100u){vita_hle_thread_leave_main();vita_mem_free();return -1;}
    r0=id;r1=0;r2=0;vita_hle_sceKernelStartThread();
    if(r0!=0){vita_hle_thread_leave_main();vita_mem_free();return -1;}
    r0=id;r1=status;r2=0;vita_hle_sceKernelWaitThreadEnd();
    uint32_t waitResult=r0,threadStatus=vita_read32(status);
    r0=id;vita_hle_sceKernelDeleteThread();uint32_t deleteResult=r0;
    vita_hle_thread_leave_main();vita_mem_free();
    return waitResult==0&&deleteResult==0&&threadStatus==42u?0:-1;
}
