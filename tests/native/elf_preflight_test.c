#include "elf_preflight.h"

#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

static void w16(uint8_t *p, uint16_t v) { p[0]=(uint8_t)v; p[1]=(uint8_t)(v>>8); }
static void w32(uint8_t *p, uint32_t v) {
    p[0]=(uint8_t)v; p[1]=(uint8_t)(v>>8); p[2]=(uint8_t)(v>>16); p[3]=(uint8_t)(v>>24);
}
static void make_elf(const char *path) {
    uint8_t b[0x200] = {0};
    memcpy(b, "\x7f" "ELF", 4);
    b[4]=1; b[5]=1; b[6]=1;
    w16(b+18,40); w32(b+20,1); w32(b+28,52);
    w16(b+40,52); w16(b+42,32); w16(b+44,1);
    w32(b+52,1); w32(b+56,0x100); w32(b+60,0x81000000);
    w32(b+68,0x20); w32(b+72,0x40); w32(b+76,5); w32(b+80,0x1000);
    FILE *f=fopen(path,"wb"); assert(f); assert(fwrite(b,1,sizeof(b),f)==sizeof(b)); fclose(f);
}
static void expect_bad(const char *path, const char *needle) {
    vita_elf_info info; char error[160];
    assert(vita_elf_preflight(path,&info,error,sizeof(error))!=0);
    assert(strstr(error,needle)!=NULL);
}
int main(void) {
    const char *path="elf-preflight-fixture.elf";
    make_elf(path);
    vita_elf_info info; char error[160];
    assert(vita_elf_preflight(path,&info,error,sizeof(error))==0);
    assert(info.segments==1 && info.lowest==0x81000000u && info.highest==0x81000040u);

    /* filesz must not exceed memsz. */
    FILE *f=fopen(path,"r+b"); assert(f); assert(fseek(f,0x44,SEEK_SET)==0);
    uint8_t word[4]; w32(word,0x80); assert(fwrite(word,1,4,f)==4); fclose(f);
    expect_bad(path,"filesz > memsz");

    /* Restore and corrupt the program-header table bounds. */
    make_elf(path); f=fopen(path,"r+b"); assert(f);
    assert(fseek(f,28,SEEK_SET)==0); w32(word,0x1F0); assert(fwrite(word,1,4,f)==4); fclose(f);
    expect_bad(path,"program-header table");

    /* Restore and force guest-address overflow. */
    make_elf(path); f=fopen(path,"r+b"); assert(f);
    assert(fseek(f,0x3C,SEEK_SET)==0); w32(word,0xFFFFFFF0u); assert(fwrite(word,1,4,f)==4);
    assert(fseek(f,0x48,SEEK_SET)==0); w32(word,0x40); assert(fwrite(word,1,4,f)==4); fclose(f);
    expect_bad(path,"overflows 32-bit");

    remove(path);
    puts("PASS: Vita ELF preflight validates ARM32 headers, PT_LOAD bounds, alignment and address overflow");
    return 0;
}
