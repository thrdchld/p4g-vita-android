#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define main vita_armrecomp_cli_main
#include "main.c"
#undef main

static pthread_mutex_t g_cli_mutex = PTHREAD_MUTEX_INITIALIZER;

JNIEXPORT jint JNICALL
Java_io_github_p4grecomp_VitaRecompActivity_runCommand(
        JNIEnv *env, jclass type, jobjectArray java_args, jstring java_log_path) {
    (void)type;
    if (!java_args || !java_log_path) return 90;
    const char *log_path = (*env)->GetStringUTFChars(env, java_log_path, NULL);
    if (!log_path) return 91;

    jsize count = (*env)->GetArrayLength(env, java_args);
    if (count < 1 || count > 12) {
        (*env)->ReleaseStringUTFChars(env, java_log_path, log_path);
        return 92;
    }

    char **argv = (char **)calloc((size_t)count + 2, sizeof(char *));
    if (!argv) {
        (*env)->ReleaseStringUTFChars(env, java_log_path, log_path);
        return 93;
    }
    argv[0] = (char *)"armrecomp";
    int acquired = 0;
    for (jsize i = 0; i < count; ++i) {
        jstring item = (jstring)(*env)->GetObjectArrayElement(env, java_args, i);
        if (!item) break;
        argv[i + 1] = (char *)(*env)->GetStringUTFChars(env, item, NULL);
        (*env)->DeleteLocalRef(env, item);
        if (!argv[i + 1]) break;
        acquired++;
    }
    if (acquired != count) {
        for (int i = 0; i < acquired; ++i) {
            jstring item = (jstring)(*env)->GetObjectArrayElement(env, java_args, i);
            if (item) { (*env)->ReleaseStringUTFChars(env, item, argv[i + 1]); (*env)->DeleteLocalRef(env, item); }
        }
        free(argv);
        (*env)->ReleaseStringUTFChars(env, java_log_path, log_path);
        return 94;
    }

    pthread_mutex_lock(&g_cli_mutex);
    fflush(stdout);
    fflush(stderr);
    setvbuf(stdout, NULL, _IONBF, 0);
    setvbuf(stderr, NULL, _IONBF, 0);
    int log_fd = open(log_path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    int old_out = dup(STDOUT_FILENO);
    int old_err = dup(STDERR_FILENO);
    int result = 95;
    if (log_fd >= 0 && old_out >= 0 && old_err >= 0 &&
        dup2(log_fd, STDOUT_FILENO) >= 0 && dup2(log_fd, STDERR_FILENO) >= 0) {
        dprintf(log_fd, "\n===== armrecomp command:");
        for (int i = 1; i <= count; ++i) dprintf(log_fd, " %s", argv[i]);
        dprintf(log_fd, " =====\n");
        result = vita_armrecomp_cli_main((int)count + 1, argv);
        fflush(stdout);
        fflush(stderr);
        fsync(log_fd);
    }
    if (old_out >= 0) { dup2(old_out, STDOUT_FILENO); close(old_out); }
    if (old_err >= 0) { dup2(old_err, STDERR_FILENO); close(old_err); }
    if (log_fd >= 0) close(log_fd);
    pthread_mutex_unlock(&g_cli_mutex);

    for (int i = 0; i < count; ++i) {
        jstring item = (jstring)(*env)->GetObjectArrayElement(env, java_args, i);
        if (item) { (*env)->ReleaseStringUTFChars(env, item, argv[i + 1]); (*env)->DeleteLocalRef(env, item); }
    }
    free(argv);
    (*env)->ReleaseStringUTFChars(env, java_log_path, log_path);
    return result;
}
