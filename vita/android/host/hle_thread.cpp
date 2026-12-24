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
extern "C" void vita_hle__sceKernelStartThread(void);
extern "C" void vita_hle__sceKernelWaitSema(void);
extern "C" void vita_hle__sceKernelWaitThreadEnd(void);
extern "C" void vita_hle__sceKernelCreateSema(void);
extern "C" void vita_hle__sceKernelCreateMutex(void);
extern "C" void vita_hle__sceKernelLockMutex(void);
extern "C" void vita_hle__sceKernelCreateEventFlag(void);
extern "C" void vita_hle__sceKernelPollEventFlag(void);
extern "C" void vita_hle__sceKernelGetThreadInfo(void);
extern "C" void vita_hle_thread_reset(void);

struct GuestCpuContext {
    uint32_t r[13], sp, lr;
    int flagN, flagZ, flagC, flagV;
    vfp_reg vfp[32];
    int fpscrN, fpscrZ, fpscrC, fpscrV;
};
struct GuestThread {
    bool used, mainThread, started, finished;
    int id, priority;
    uint32_t attr;
    char name[32];
    uint32_t entry, stackBase, stackSize, argLength, argPointer;
    int exitStatus;
    pthread_t hostThread;
    pthread_mutex_t mutex;
    pthread_cond_t condition;
    GuestCpuContext context;
};


struct MutexObject { bool used; int id, owner, lockCount, attr; pthread_mutex_t mutex; pthread_cond_t condition; };
struct SemaObject { bool used; int id, count, maxCount; pthread_mutex_t mutex; pthread_cond_t condition; };
struct EventObject { bool used; int id, attr; uint32_t bits; pthread_mutex_t mutex; pthread_cond_t condition; };

static pthread_mutex_t g_guestExecutionMutex=PTHREAD_MUTEX_INITIALIZER;
static GuestThread g_mainThread={};
static GuestThread g_threads[MAX_GUEST_THREADS]={};
static int g_nextThreadId=0x100;
static int g_nextMutexId=0x200, g_nextSemaId=0x300, g_nextEventId=0x400;
static MutexObject g_mutexes[32]={};
static SemaObject g_semas[32]={};
static EventObject g_events[32]={};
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

template <typename Predicate, typename OnSuccess>
static bool waitWithGuestYield(pthread_mutex_t* mutex,pthread_cond_t* condition,
                               bool hasTimeout,uint32_t timeoutUs,
                               Predicate predicate,OnSuccess onSuccess) {
    GuestCpuContext caller;
    saveContext(&caller);
    pthread_mutex_unlock(&g_guestExecutionMutex);
    pthread_mutex_lock(mutex);
    int waitResult=0;
    if(hasTimeout&&timeoutUs==0&&!predicate()) waitResult=ETIMEDOUT;
    else if(hasTimeout) {
        timespec deadline{};
        clock_gettime(CLOCK_REALTIME,&deadline);
        uint64_t ns=static_cast<uint64_t>(deadline.tv_nsec)+static_cast<uint64_t>(timeoutUs)*1000ull;
        deadline.tv_sec+=static_cast<time_t>(ns/1000000000ull);
        deadline.tv_nsec=static_cast<long>(ns%1000000000ull);
        while(!predicate()&&waitResult==0)
            waitResult=pthread_cond_timedwait(condition,mutex,&deadline);
    } else {
        while(!predicate()) pthread_cond_wait(condition,mutex);
    }
    bool matched=predicate();
    if(matched) onSuccess();
    pthread_mutex_unlock(mutex);
    pthread_mutex_lock(&g_guestExecutionMutex);
    restoreContext(&caller);
    return matched&&waitResult==0;
}
static uint32_t timeoutValue(uint32_t guestPointer) {
    return guestPointer?vita_read32(guestPointer):0;
}
template <typename T>
static T* allocateSyncObject(T* objects,unsigned count,int* nextId) {
    for(unsigned i=0;i<count;i++) {
        T* object=&objects[i];
        if(object->used) continue;
        memset(object,0,sizeof(*object));
        if(pthread_mutex_init(&object->mutex,nullptr)!=0) return nullptr;
        if(pthread_cond_init(&object->condition,nullptr)!=0) {
            pthread_mutex_destroy(&object->mutex);
            return nullptr;
        }
        object->used=true;
        object->id=(*nextId)++;
        return object;
    }
    return nullptr;
}
template <typename T>
static void deleteSyncObject(T* object) {
    pthread_cond_destroy(&object->condition);
    pthread_mutex_destroy(&object->mutex);
    memset(object,0,sizeof(*object));
}
static MutexObject* findMutex(uint32_t id) {
    for(auto& object:g_mutexes) if(object.used&&object.id==static_cast<int>(id)) return &object;
    return nullptr;
}
static SemaObject* findSema(uint32_t id) {
    for(auto& object:g_semas) if(object.used&&object.id==static_cast<int>(id)) return &object;
    return nullptr;
}
static EventObject* findEvent(uint32_t id) {
    for(auto& object:g_events) if(object.used&&object.id==static_cast<int>(id)) return &object;
    return nullptr;
}
static bool eventMatches(uint32_t current,uint32_t pattern,uint32_t waitType) {
    return (waitType&1u)?((current&pattern)!=0):((current&pattern)==pattern);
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
static uint32_t createThread(uint32_t entry,int priority,uint32_t stackSize,
                             uint32_t namePointer,uint32_t attr) {
    if(entry==0)return HLE_ERROR;if(stackSize<MIN_STACK_SIZE)stackSize=DEFAULT_STACK_SIZE;
    if(stackSize>MAX_STACK_SIZE)return HLE_ERROR;stackSize=(stackSize+15u)&~15u;
    uint32_t savedR0=r0;r0=stackSize;vita_hle_malloc();uint32_t stackBase=r0;r0=savedR0;
    if(stackBase==0||static_cast<uint64_t>(stackBase)+stackSize>0xFFFFFFFFull)return HLE_ERROR;
    GuestThread* t=allocateThread();if(!t)return HLE_ERROR;
    t->entry=entry;t->priority=priority;t->attr=attr;
    t->stackBase=stackBase;t->stackSize=stackSize;
    if(namePointer) {
        uint32_t available=vita_mem_avail(namePointer);
        uint32_t count=available<31u?available:31u;
        for(uint32_t i=0;i<count;i++) {
            t->name[i]=static_cast<char>(vita_read8(namePointer+i));
            if(t->name[i]=='\0')break;
        }
        t->name[31]='\0';
    }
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

extern "C" void vita_hle_thread_enter_main(uint32_t stackBase,uint32_t stackSize,uint32_t entry) {
    pthread_mutex_lock(&g_guestExecutionMutex);
    if(!g_mainSyncInitialized){pthread_mutex_init(&g_mainThread.mutex,nullptr);pthread_cond_init(&g_mainThread.condition,nullptr);g_mainSyncInitialized=true;}
    g_mainThread.used=true;g_mainThread.mainThread=true;g_mainThread.started=true;g_mainThread.finished=false;
    g_mainThread.id=1;g_mainThread.priority=0x10000100;
    g_mainThread.entry=entry;g_mainThread.stackBase=stackBase;g_mainThread.stackSize=stackSize;
    memcpy(g_mainThread.name,"main",5);
    g_currentThread=&g_mainThread;saveContext(&g_mainThread.context);
}
extern "C" void vita_hle_thread_leave_main(void) {
    if(g_currentThread!=&g_mainThread)return;saveContext(&g_mainThread.context);
    finishThread(&g_mainThread,static_cast<int>(r0));g_currentThread=nullptr;pthread_mutex_unlock(&g_guestExecutionMutex);
}
extern "C" void vita_hle_sceKernelCreateThreadForUser(void) {
    // FW 3.60's public wrapper takes sceKernelCreateThreadForUser_opt:
    // a 0x18-byte structure whose first field is a pointer to the optional
    // SceKernelThreadOptParam (0x1C bytes). Neither structure contains the
    // requested stack size, so use the host's current default stack size.
    const uint32_t userOpt=r3;
    const uint32_t threadOpt=userOpt?vita_read32(userOpt):0;
    const uint32_t optSize=threadOpt?vita_read32(threadOpt):0;
    const uint32_t attr=(threadOpt&&optSize>=0x1Cu)?vita_read32(threadOpt+4u):0;
    __android_log_print(ANDROID_LOG_INFO,HLE_TAG,
        "THREAD_CREATE_USER option=0x%08X thread_option=0x%08X attr=0x%08X stack=%u",
        userOpt,threadOpt,attr,DEFAULT_STACK_SIZE);
    r0=createThread(r1,static_cast<int>(r2),DEFAULT_STACK_SIZE,r0,attr);
}
extern "C" void vita_hle_sceKernelCreateThread(void) {
    uint32_t namePointer=r0,threadOpt=r3;
    uint32_t optSize=threadOpt?vita_read32(threadOpt):0;
    uint32_t attr=(threadOpt&&optSize>=0x1Cu)?vita_read32(threadOpt+4u):0;
    r0=createThread(r1,static_cast<int>(r2),DEFAULT_STACK_SIZE,namePointer,attr);
}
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


extern "C" void vita_hle_sceKernelCreateMutex(void) {
    int initCount=static_cast<int>(r2);
    if(initCount<0||initCount>1){r0=HLE_ERROR;return;}
    MutexObject* m=allocateSyncObject(g_mutexes,32,&g_nextMutexId);
    if(!m){r0=HLE_ERROR;return;}
    m->attr=static_cast<int>(r1);
    m->owner=initCount?(g_currentThread?g_currentThread->id:1):0;
    m->lockCount=initCount;
    r0=static_cast<uint32_t>(m->id);
}
extern "C" void vita_hle_sceKernelDeleteMutex(void) {
    MutexObject* m=findMutex(r0);
    if(!m){r0=HLE_ERROR;return;}
    pthread_mutex_lock(&m->mutex);
    bool locked=m->lockCount!=0;
    pthread_mutex_unlock(&m->mutex);
    if(locked){r0=HLE_ERROR;return;}
    deleteSyncObject(m);r0=0;
}
extern "C" void vita_hle_sceKernelLockMutex(void) {
    uint32_t id=r0;int count=static_cast<int>(r1);uint32_t timeoutPointer=r2;
    MutexObject* m=findMutex(id);int owner=g_currentThread?g_currentThread->id:1;
    if(!m||count<=0){r0=HLE_ERROR;return;}
    bool ok=waitWithGuestYield(&m->mutex,&m->condition,timeoutPointer!=0,
        timeoutValue(timeoutPointer),[&](){return m->owner==0||m->owner==owner;},
        [&](){m->owner=owner;m->lockCount+=count;});
    r0=ok?0:HLE_ERROR;
}
extern "C" void vita_hle_sceKernelLockMutexCB(void){vita_hle_sceKernelLockMutex();}
extern "C" void vita_hle_sceKernelTryLockMutex(void) {
    MutexObject* m=findMutex(r0);int count=static_cast<int>(r1);
    int owner=g_currentThread?g_currentThread->id:1;
    if(!m||count<=0){r0=HLE_ERROR;return;}
    pthread_mutex_lock(&m->mutex);
    bool ok=m->owner==0||m->owner==owner;
    if(ok){m->owner=owner;m->lockCount+=count;}
    pthread_mutex_unlock(&m->mutex);r0=ok?0:HLE_ERROR;
}
extern "C" void vita_hle_sceKernelUnlockMutex(void) {
    MutexObject* m=findMutex(r0);int count=static_cast<int>(r1);
    int owner=g_currentThread?g_currentThread->id:1;
    if(!m||count<=0){r0=HLE_ERROR;return;}
    pthread_mutex_lock(&m->mutex);
    bool ok=m->owner==owner&&m->lockCount>=count;
    if(ok){m->lockCount-=count;if(m->lockCount==0){m->owner=0;pthread_cond_broadcast(&m->condition);}}
    pthread_mutex_unlock(&m->mutex);r0=ok?0:HLE_ERROR;
}
extern "C" void vita_hle_sceKernelCancelMutex(void) {
    MutexObject* m=findMutex(r0);int newCount=static_cast<int>(r1);uint32_t waiters=r2;
    if(!m||newCount<0){r0=HLE_ERROR;return;}
    pthread_mutex_lock(&m->mutex);m->lockCount=newCount;
    m->owner=newCount?(g_currentThread?g_currentThread->id:1):0;
    pthread_cond_broadcast(&m->condition);pthread_mutex_unlock(&m->mutex);
    if(waiters)vita_write32(waiters,0);r0=0;
}
extern "C" void vita_hle_sceKernelCloseMutex(void){vita_hle_sceKernelDeleteMutex();}
extern "C" void vita_hle_sceKernelOpenMutex(void){r0=HLE_ERROR;}

extern "C" void vita_hle_sceKernelCreateSema(void) {
    int initial=static_cast<int>(r2),maximum=static_cast<int>(r3);
    if(initial<0||maximum<=0||initial>maximum){r0=HLE_ERROR;return;}
    SemaObject* sema=allocateSyncObject(g_semas,32,&g_nextSemaId);
    if(!sema){r0=HLE_ERROR;return;}
    sema->count=initial;sema->maxCount=maximum;r0=static_cast<uint32_t>(sema->id);
}
extern "C" void vita_hle_sceKernelDeleteSema(void) {
    SemaObject* sema=findSema(r0);if(!sema){r0=HLE_ERROR;return;}
    pthread_mutex_lock(&sema->mutex);bool waiters=false;
    pthread_mutex_unlock(&sema->mutex);
    (void)waiters;deleteSyncObject(sema);r0=0;
}
extern "C" void vita_hle_sceKernelSignalSema(void) {
    SemaObject* sema=findSema(r0);int signal=static_cast<int>(r1);
    if(!sema||signal<=0){r0=HLE_ERROR;return;}
    pthread_mutex_lock(&sema->mutex);
    bool ok=sema->count<=sema->maxCount-signal;
    if(ok){sema->count+=signal;pthread_cond_broadcast(&sema->condition);}
    pthread_mutex_unlock(&sema->mutex);r0=ok?0:HLE_ERROR;
}
extern "C" void vita_hle_sceKernelWaitSema(void) {
    uint32_t id=r0;int count=static_cast<int>(r1);uint32_t timeoutPointer=r2;
    SemaObject* sema=findSema(id);if(!sema||count<=0){r0=HLE_ERROR;return;}
    bool ok=waitWithGuestYield(&sema->mutex,&sema->condition,timeoutPointer!=0,
        timeoutValue(timeoutPointer),[&](){return sema->count>=count;},
        [&](){sema->count-=count;});
    r0=ok?0:HLE_ERROR;
}
extern "C" void vita_hle_sceKernelWaitSemaCB(void){vita_hle_sceKernelWaitSema();}
extern "C" void vita_hle_sceKernelPollSema(void) {
    SemaObject* sema=findSema(r0);int count=static_cast<int>(r1);
    if(!sema||count<=0){r0=HLE_ERROR;return;}
    pthread_mutex_lock(&sema->mutex);bool ok=sema->count>=count;
    if(ok)sema->count-=count;pthread_mutex_unlock(&sema->mutex);r0=ok?0:HLE_ERROR;
}
extern "C" void vita_hle_sceKernelCancelSema(void) {
    SemaObject* sema=findSema(r0);int newCount=static_cast<int>(r1);uint32_t waiters=r2;
    if(!sema||newCount<0||newCount>sema->maxCount){r0=HLE_ERROR;return;}
    pthread_mutex_lock(&sema->mutex);sema->count=newCount;
    pthread_cond_broadcast(&sema->condition);pthread_mutex_unlock(&sema->mutex);
    if(waiters)vita_write32(waiters,0);r0=0;
}
extern "C" void vita_hle_sceKernelOpenSema(void){r0=HLE_ERROR;}
extern "C" void vita_hle_sceKernelCloseSema(void){vita_hle_sceKernelDeleteSema();}

extern "C" void vita_hle_sceKernelCreateEventFlag(void) {
    EventObject* event=allocateSyncObject(g_events,32,&g_nextEventId);
    if(!event){r0=HLE_ERROR;return;}
    event->attr=static_cast<int>(r1);event->bits=r2;r0=static_cast<uint32_t>(event->id);
}
extern "C" void vita_hle_sceKernelSetEventFlag(void) {
    EventObject* event=findEvent(r0);if(!event){r0=HLE_ERROR;return;}
    pthread_mutex_lock(&event->mutex);event->bits|=r1;
    pthread_cond_broadcast(&event->condition);pthread_mutex_unlock(&event->mutex);r0=0;
}
extern "C" void vita_hle_sceKernelClearEventFlag(void) {
    EventObject* event=findEvent(r0);if(!event){r0=HLE_ERROR;return;}
    pthread_mutex_lock(&event->mutex);event->bits&=r1;
    pthread_mutex_unlock(&event->mutex);r0=0;
}
extern "C" void vita_hle_sceKernelPollEventFlag(void) {
    EventObject* event=findEvent(r0);uint32_t pattern=r1,waitType=r2,outPointer=r3;
    if(!event){r0=HLE_ERROR;return;}
    pthread_mutex_lock(&event->mutex);bool ok=eventMatches(event->bits,pattern,waitType);
    uint32_t matched=event->bits;
    if(ok){if(waitType&2u)event->bits=0;else if(waitType&4u)event->bits&=~pattern;}
    pthread_mutex_unlock(&event->mutex);
    if(ok&&outPointer)vita_write32(outPointer,matched);r0=ok?0:HLE_ERROR;
}
extern "C" void vita_hle_sceKernelWaitEventFlag(void) {
    uint32_t id=r0,pattern=r1,waitType=r2,outPointer=r3;
    uint32_t timeoutPointer=vita_read32(sp);
    EventObject* event=findEvent(id);if(!event){r0=HLE_ERROR;return;}
    uint32_t matched=0;
    bool ok=waitWithGuestYield(&event->mutex,&event->condition,timeoutPointer!=0,
        timeoutValue(timeoutPointer),[&](){return eventMatches(event->bits,pattern,waitType);},
        [&](){matched=event->bits;if(waitType&2u)event->bits=0;else if(waitType&4u)event->bits&=~pattern;});
    if(ok&&outPointer)vita_write32(outPointer,matched);r0=ok?0:HLE_ERROR;
}
extern "C" void vita_hle_sceKernelWaitEventFlagCB(void){vita_hle_sceKernelWaitEventFlag();}

extern "C" void vita_hle_sceKernelCancelEventFlag(void) {
    EventObject* event=findEvent(r0);uint32_t setPattern=r1,waiters=r2;
    if(!event){r0=HLE_ERROR;return;}
    pthread_mutex_lock(&event->mutex);event->bits=setPattern;
    pthread_cond_broadcast(&event->condition);pthread_mutex_unlock(&event->mutex);
    if(waiters)vita_write32(waiters,0);r0=0;
}

extern "C" void vita_hle_sceKernelDeleteEventFlag(void) {
    EventObject* event=findEvent(r0);if(!event){r0=HLE_ERROR;return;}
    deleteSyncObject(event);r0=0;
}



/** Host-only sync smoke: the worker signals a semaphore before returning. */
extern "C" int vita_hle_thread_sync_smoke(uint32_t entry) {
    if(vita_mem_init(0x81000000u,0x120000u)!=0)return -1;
    vita_heap_init(0x81001000u,0x80000u);sp=0x8110FFF0u;
    vita_hle_thread_enter_main(0x81100000u,0x10000u,entry);
    r0=0x81000020u;r1=0;r2=0;r3=1;vita_hle__sceKernelCreateSema();
    uint32_t semaId=r0;
    if(semaId<0x300u){vita_hle_thread_leave_main();vita_mem_free();return -1;}
    const uint32_t userOpt=0x81000040u,threadOpt=0x81000060u;
    vita_write32(userOpt,threadOpt);vita_write32(userOpt+4u,0);
    vita_write32(userOpt+8u,0);vita_write32(userOpt+12u,0);
    vita_write32(userOpt+16u,0);vita_write32(userOpt+20u,0);
    vita_write32(threadOpt,0x1Cu);vita_write32(threadOpt+4u,0);
    vita_write32(threadOpt+8u,0);vita_write32(threadOpt+12u,0);
    vita_write32(threadOpt+16u,0);vita_write32(threadOpt+20u,0);
    vita_write32(threadOpt+24u,0);
    r0=0x81000020u;r1=entry;r2=0x10000100u;r3=userOpt;vita_hle_sceKernelCreateThreadForUser();
    uint32_t threadId=r0;
    if(threadId<0x100u){r0=semaId;vita_hle_sceKernelDeleteSema();vita_hle_thread_leave_main();vita_mem_free();return -1;}
    r0=threadId;r1=0;r2=semaId;vita_hle__sceKernelStartThread();
    if(r0!=0){r0=threadId;vita_hle_sceKernelDeleteThread();r0=semaId;vita_hle_sceKernelDeleteSema();vita_hle_thread_leave_main();vita_mem_free();return -1;}
    r0=semaId;r1=1;r2=0;vita_hle__sceKernelWaitSema();
    uint32_t semaWaitResult=r0;
    r0=threadId;r1=0;r2=0;vita_hle__sceKernelWaitThreadEnd();
    uint32_t threadWaitResult=r0;
    r0=threadId;vita_hle_sceKernelDeleteThread();uint32_t threadDeleteResult=r0;
    r0=semaId;vita_hle_sceKernelDeleteSema();uint32_t semaDeleteResult=r0;

    r0=0x81000020u;r1=0;r2=0;r3=0;vita_hle__sceKernelCreateMutex();
    uint32_t mutexId=r0;
    r0=mutexId;r1=1;r2=0;vita_hle__sceKernelLockMutex();uint32_t mutexLock=r0;
    r0=mutexId;r1=1;vita_hle_sceKernelTryLockMutex();uint32_t mutexTry=r0;
    r0=mutexId;r1=2;vita_hle_sceKernelUnlockMutex();uint32_t mutexUnlock=r0;
    r0=mutexId;vita_hle_sceKernelDeleteMutex();uint32_t mutexDelete=r0;

    r0=0x81000020u;r1=0;r2=0;r3=0;vita_hle__sceKernelCreateEventFlag();
    uint32_t eventId=r0;
    r0=eventId;r1=1;vita_hle_sceKernelSetEventFlag();uint32_t eventSet=r0;
    r0=eventId;r1=1;r2=0;r3=0x81000080u;vita_hle__sceKernelPollEventFlag();
    uint32_t eventPoll=r0,eventBits=vita_read32(0x81000080u);
    r0=eventId;r1=0;vita_hle_sceKernelClearEventFlag();uint32_t eventClear=r0;
    r0=eventId;r1=1;r2=0;r3=0;vita_hle__sceKernelPollEventFlag();
    bool eventCleared=(r0==HLE_ERROR);
    r0=eventId;vita_hle_sceKernelDeleteEventFlag();uint32_t eventDelete=r0;

    // Leave one synchronization object alive so reset must destroy it,
    // reset UID counters, and permit a clean second runtime initialization.
    r0=0x81000020u;r1=0;r2=0;r3=0;vita_hle__sceKernelCreateMutex();
    uint32_t orphanMutexId=r0;
    vita_hle_thread_leave_main();
    vita_hle_thread_reset();
    vita_hle_thread_enter_main(0x81100000u,0x10000u,entry);
    r0=0x81000020u;r1=0;r2=0;r3=0;vita_hle__sceKernelCreateMutex();
    uint32_t resetMutexId=r0;
    r0=resetMutexId;vita_hle_sceKernelDeleteMutex();uint32_t resetDelete=r0;
    vita_hle_thread_leave_main();vita_mem_free();
    return semaWaitResult==0&&threadWaitResult==0&&threadDeleteResult==0&&
        semaDeleteResult==0&&mutexId>=0x200u&&mutexLock==0&&mutexTry==0&&
        mutexUnlock==0&&mutexDelete==0&&eventId>=0x400u&&eventSet==0&&
        eventPoll==0&&eventBits==1&&eventClear==0&&eventCleared&&eventDelete==0&&
        orphanMutexId>=0x200u&&resetMutexId==0x200u&&resetDelete==0?0:-1;
}

/** CI-only real-thread smoke using a synthetic translated entry point. */
extern "C" int vita_hle_thread_smoke(uint32_t entry) {
    // The real user-thread wrapper defaults to a 64 KiB stack. Keep the
    // synthetic test heap large enough for that allocation and place the
    // main-thread stack above it instead of weakening the runtime default.
    if(vita_mem_init(0x81000000u,0x120000u)!=0)return -1;
    vita_heap_init(0x81001000u,0x80000u);sp=0x8110FFF0u;
    vita_hle_thread_enter_main(0x81100000u,0x10000u,entry);
    const uint32_t userOpt=0x81000040u,threadOpt=0x81000060u,status=0x81000080u;
    const uint32_t info=0x810000A0u;
    const char* threadName="smoke-thread";
    for(uint32_t i=0;threadName[i]&&i<31u;i++)
        vita_write8(0x81000020u+i,static_cast<uint8_t>(threadName[i]));
    vita_write8(0x81000020u+static_cast<uint32_t>(strlen(threadName)),0);
    vita_write32(info,0x80u);
    r0=1;r1=info;r2=0;vita_hle__sceKernelGetThreadInfo();
    bool mainInfoMatches=r0==0&&vita_read32(info+44u)==1u&&
        vita_read32(info+48u)==entry&&vita_read8(info+8u)=='m';
    // Match the VitaSDK FW 3.60 layouts: wrapper { opt_param, reserved... }
    // and SceKernelThreadOptParam { size, attr, kStackMemType, ... }.
    vita_write32(userOpt,threadOpt);vita_write32(userOpt+4u,0);
    vita_write32(userOpt+8u,0);vita_write32(userOpt+12u,0);
    vita_write32(userOpt+16u,0);vita_write32(userOpt+20u,0);
    vita_write32(threadOpt,0x1Cu);vita_write32(threadOpt+4u,0);
    vita_write32(threadOpt+8u,0);vita_write32(threadOpt+12u,0);
    vita_write32(threadOpt+16u,0);vita_write32(threadOpt+20u,0);
    vita_write32(threadOpt+24u,0);vita_write32(status,0);
    r0=0x81000020u;r1=entry;r2=0x10000100u;r3=userOpt;vita_hle_sceKernelCreateThreadForUser();
    uint32_t id=r0;if(id<0x100u){
        __android_log_print(ANDROID_LOG_ERROR,HLE_TAG,"THREAD_SMOKE_FAIL stage=create result=0x%08X",id);
        vita_hle_thread_leave_main();vita_mem_free();return -1;
    }
    vita_write32(info,0x80u);
    r0=id;r1=info;r2=0;vita_hle__sceKernelGetThreadInfo();
    uint32_t infoResult=r0;
    bool nameMatches=true;
    for(uint32_t i=0;i<strlen(threadName);i++)
        if(vita_read8(info+8u+i)!=static_cast<uint8_t>(threadName[i]))nameMatches=false;
    bool infoMatches=infoResult==0&&vita_read32(info+4u)==1u&&
        vita_read32(info+40u)==0u&&vita_read32(info+44u)==16u&&
        vita_read32(info+48u)==entry&&vita_read32(info+56u)==DEFAULT_STACK_SIZE&&
        static_cast<int32_t>(vita_read32(info+60u))==0x10000100&&nameMatches;
    r0=id;r1=0;r2=0;vita_hle_sceKernelStartThread();
    if(r0!=0){
        __android_log_print(ANDROID_LOG_ERROR,HLE_TAG,"THREAD_SMOKE_FAIL stage=start result=0x%08X id=%u",r0,id);
        vita_hle_thread_leave_main();vita_mem_free();return -1;
    }
    r0=id;r1=status;r2=0;vita_hle_sceKernelWaitThreadEnd();
    uint32_t waitResult=r0,threadStatus=vita_read32(status);
    r0=id;vita_hle_sceKernelDeleteThread();uint32_t deleteResult=r0;
    __android_log_print(ANDROID_LOG_INFO,HLE_TAG,
        "THREAD_SMOKE_RESULT id=%u wait=0x%08X status=%u delete=0x%08X",
        id,waitResult,threadStatus,deleteResult);
    vita_hle_thread_leave_main();vita_mem_free();
    return mainInfoMatches&&infoMatches&&waitResult==0&&deleteResult==0&&threadStatus==42u?0:-1;
}

extern "C" int vita_hle_thread_has_active_workers(void) {
    for(unsigned i=0;i<MAX_GUEST_THREADS;i++) {
        GuestThread* t=&g_threads[i];
        if(!t->used||!t->started)continue;
        pthread_mutex_lock(&t->mutex);
        bool active=!t->finished;
        pthread_mutex_unlock(&t->mutex);
        if(active)return 1;
    }
    return 0;
}

extern "C" void vita_hle_thread_reset(void) {
    if(vita_hle_thread_has_active_workers()) {
        __android_log_print(ANDROID_LOG_ERROR,HLE_TAG,
            "THREAD_RESET_REFUSED: guest workers are still active.");
        return;
    }
    for(unsigned i=0;i<MAX_GUEST_THREADS;i++) {
        GuestThread* t=&g_threads[i];
        if(!t->used)continue;
        pthread_mutex_lock(&t->mutex);
        bool finished=t->finished;
        pthread_mutex_unlock(&t->mutex);
        if(t->started&&!finished)continue;
        if(t->started)pthread_join(t->hostThread,nullptr);
        pthread_cond_destroy(&t->condition);
        pthread_mutex_destroy(&t->mutex);
        memset(t,0,sizeof(*t));
    }
    if(g_mainSyncInitialized) {
        pthread_cond_destroy(&g_mainThread.condition);
        pthread_mutex_destroy(&g_mainThread.mutex);
        memset(&g_mainThread,0,sizeof(g_mainThread));
        g_mainSyncInitialized=false;
    }
    // No guest workers remain when the host calls reset, so all HLE
    // synchronization objects can now be destroyed safely as well.
    for(auto& object:g_mutexes)if(object.used)deleteSyncObject(&object);
    for(auto& object:g_semas)if(object.used)deleteSyncObject(&object);
    for(auto& object:g_events)if(object.used)deleteSyncObject(&object);
    g_nextThreadId=0x100;
    g_nextMutexId=0x200;g_nextSemaId=0x300;g_nextEventId=0x400;
    g_currentThread=nullptr;
}

/* Exact raw-export names used by the pinned SceKernelThreadMgr NID database. */

/* _sceKernelGetThreadInfo: SceKernelThreadInfo is 0x80 bytes on FW 3.60. */
extern "C" void vita_hle__sceKernelGetThreadInfo(void) {
    uint32_t id=r0,info=r1;
    GuestThread* t=findThread(id);
    if(!t||info==0||vita_mem_ptr(info,0x80u)==nullptr||
       vita_read32(info)<0x80u) { r0=HLE_ERROR;return; }

    for(uint32_t offset=4;offset<0x80u;offset+=4u)
        vita_write32(info+offset,0);
    vita_write32(info,0x80u);
    vita_write32(info+4u,1u); // processId
    for(uint32_t i=0;i<32u;i++)
        vita_write8(info+8u+i,static_cast<uint8_t>(t->name[i]));
    vita_write32(info+40u,t->attr);

    pthread_mutex_lock(&t->mutex);
    const bool started=t->started;
    const bool finished=t->finished;
    const int exitStatus=t->exitStatus;
    pthread_mutex_unlock(&t->mutex);
    const uint32_t status=finished||!started?16u:
        (t==g_currentThread?1u:2u); // DORMANT / RUNNING / READY
    vita_write32(info+44u,status);
    vita_write32(info+48u,t->entry);
    vita_write32(info+52u,t==g_currentThread?sp:t->context.sp);
    vita_write32(info+56u,t->stackSize);
    vita_write32(info+60u,static_cast<uint32_t>(t->priority));
    vita_write32(info+64u,static_cast<uint32_t>(t->priority));
    vita_write32(info+68u,0u); // default/inherited CPU affinity
    vita_write32(info+72u,0u);
    vita_write32(info+76u,0u);
    vita_write32(info+80u,0u);
    vita_write32(info+84u,0u); // waitType
    vita_write32(info+88u,0u); // waitId
    vita_write32(info+92u,static_cast<uint32_t>(exitStatus));
    r0=0;
}
extern "C" void vita_hle_sceKernelGetThreadInfo(void){vita_hle__sceKernelGetThreadInfo();}
extern "C" void vita_hle_ksceKernelGetThreadInfo(void){vita_hle__sceKernelGetThreadInfo();}

extern "C" void vita_hle__sceKernelCancelEventFlag(void){vita_hle_sceKernelCancelEventFlag();}
extern "C" void vita_hle__sceKernelCancelMutex(void){vita_hle_sceKernelCancelMutex();}
extern "C" void vita_hle__sceKernelCancelSema(void){vita_hle_sceKernelCancelSema();}
extern "C" void vita_hle__sceKernelCreateEventFlag(void){vita_hle_sceKernelCreateEventFlag();}
extern "C" void vita_hle__sceKernelCreateMutex(void){vita_hle_sceKernelCreateMutex();}
extern "C" void vita_hle__sceKernelCreateSema(void){vita_hle_sceKernelCreateSema();}
extern "C" void vita_hle__sceKernelGetThreadExitStatus(void){vita_hle_sceKernelGetThreadExitStatus();}
extern "C" void vita_hle__sceKernelLockMutex(void){vita_hle_sceKernelLockMutex();}
extern "C" void vita_hle__sceKernelLockMutexCB(void){vita_hle_sceKernelLockMutexCB();}
extern "C" void vita_hle__sceKernelPollEventFlag(void){vita_hle_sceKernelPollEventFlag();}
extern "C" void vita_hle__sceKernelStartThread(void){vita_hle_sceKernelStartThread();}
extern "C" void vita_hle__sceKernelWaitEventFlag(void){vita_hle_sceKernelWaitEventFlag();}
extern "C" void vita_hle__sceKernelWaitEventFlagCB(void){vita_hle_sceKernelWaitEventFlagCB();}
extern "C" void vita_hle__sceKernelWaitSema(void){vita_hle_sceKernelWaitSema();}
extern "C" void vita_hle__sceKernelWaitSemaCB(void){vita_hle_sceKernelWaitSemaCB();}
extern "C" void vita_hle__sceKernelWaitThreadEnd(void){vita_hle_sceKernelWaitThreadEnd();}
extern "C" void vita_hle__sceKernelWaitThreadEndCB(void){vita_hle_sceKernelWaitThreadEndCB();}
