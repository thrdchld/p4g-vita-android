package io.github.p4grecomp;

import java.io.*;
import java.util.*;

public final class VitaBatchAnalyzerTest {
    public static void main(String[] args) throws Exception {
        File root=new File(args[0]); File out=new File(args[1]); root.mkdirs(); out.mkdirs();
        File main=new File(root,"eboot.bin"); write(main,"SELF");
        File nidDb=new File(out,"nid-db"); nidDb.mkdirs();
        File plugin=new File(root,"sce_module/test.suprx"); write(plugin,"SELF");
        File encrypted=new File(root,"sce_module/encrypted.suprx"); write(encrypted,"SELF");
        File plain=new File(root,"sce_module/plain.elf"); writeSyntheticElf(plain);
        VitaGameInstaller.Result inventory=new VitaGameInstaller.Result();
        inventory.modules.add("sce_module/test.suprx");
        inventory.modules.add("sce_module/encrypted.suprx");
        inventory.modules.add("sce_module/plain.elf");
        List<String> commands=new ArrayList<>();
        VitaBatchAnalyzer.Result result=VitaBatchAnalyzer.run(root,out,new File(out,"latest.log"),
            inventory,main,nidDb,(log,a)->{
                String cmd=a[0];
                if (cmd.equals("funcs") && (a.length != 3 || !a[2].equals(nidDb.getAbsolutePath())))
                    throw new AssertionError("funcs did not receive the NID database");
                if (cmd.equals("emit") && (a.length != 5 || !a[4].equals(nidDb.getAbsolutePath())))
                    throw new AssertionError("emit did not receive the NID database");
                if(cmd.equals("info")) {
                    String kind=new File(a[1]).getName().contains("encrypted")
                        ? "SELF (SCE) with encrypted segments"
                        : new File(a[1]).getName().endsWith(".elf") ? "ELF32" : "SELF (SCE) with no encrypted segments";
                    try(FileWriter w=new FileWriter(log,true)){w.write(kind+"\n");}
                } else if(cmd.equals("extract")) {
                    writeSyntheticElf(new File(a[2]));
                } else if(cmd.equals("emit")) {
                    write(new File(a[2]),"/* generated C */\\n#include <stdint.h>\\nvoid vita_func_81000000(void);\\nvoid vita_func_81000000(void) { r0 = 1; }\\nvoid vita_hle_test(void) { }\\n");
                    try(FileWriter w=new FileWriter(log,true)){w.write("trapped       3  (0.1%)\n");}
                } else if(cmd.equals("discover")) {
                    try(FileWriter w=new FileWriter(log,true)){
                        w.write("functions: 12\nfirmware libraries needed (4 functions across 2 libraries)\n");
                    }
                }
                commands.add(cmd+":"+new File(a[1]).getName());
                return 0;
            },(pct,stage,detail)->{});
        check(result.total==4,"candidate count "+result.total);
        check(result.analyzed==3,"analyzed "+result.analyzed);
        check(result.skipped==1,"skipped "+result.skipped);
        check("ANALYZED".equals(result.mainStatus),"main status "+result.mainStatus);
        check(result.mainFunctions==12,"function metric "+result.mainFunctions);
        check(result.mainTrapped==3,"trap metric "+result.mainTrapped);
        check(new File(out,"recomp_funcs.c").isFile(),"main output missing");
        check(new File(out,"recomp_funcs_parts/recomp_funcs_000.c").isFile(),"main source was not split");
        check(new File(out,"recomp_funcs_dispatch.c").isFile(),"dispatch source missing");
        check(new File(out,"modules.tsv").isFile(),"manifest missing");
        check(new File(out,"vita_imports.tsv").isFile(),"main Vita import inventory missing");
        check(new File(out,"vita_exports.tsv").isFile(),"main Vita export inventory missing");
        check(new File(out,"vita_module_link_plan.tsv").isFile(),"cross-module link plan missing");
        check(commands.stream().noneMatch(s->s.contains("encrypted")&&s.startsWith("cover")),"encrypted module entered decoder");
        check(commands.stream().filter(s->s.startsWith("emit:")).count()==3,"expected three emit commands");
        System.out.println("PASS: main-first batch analysis, SELF extraction, ELF module, encrypted-module skip, metrics and manifest");
    }

    private static void writeSyntheticElf(File file)throws Exception{
        File parent=file.getParentFile(); if(parent!=null)parent.mkdirs();
        try(RandomAccessFile out=new RandomAccessFile(file,"rw")){
            out.setLength(0x300);
            out.seek(0); out.write(new byte[]{0x7f,'E','L','F',1,1,1,0});
            out.seek(18); write16(out,40);
            out.seek(24); write32(out,0x20);
            out.seek(28); write32(out,52);
            out.seek(42); write16(out,32); write16(out,1);
            out.seek(52); write32(out,1); write32(out,0x100); write32(out,0x81000000L);
            write32(out,0); write32(out,0x200); write32(out,0x200); write32(out,5); write32(out,4);
            out.seek(0x122); write16(out,0x0100);
            out.seek(0x124); out.write("SyntheticP4G".getBytes("US-ASCII"));
            out.seek(0x164); write32(out,0x80);
        }
    }
    private static void write16(RandomAccessFile out,int value)throws Exception{
        out.write(value&0xff);out.write((value>>>8)&0xff);
    }
    private static void write32(RandomAccessFile out,long value)throws Exception{
        write16(out,(int)value);write16(out,(int)(value>>>16));
    }

    private static void write(File f,String s)throws Exception{
        File p=f.getParentFile(); if(p!=null)p.mkdirs();
        try(FileWriter w=new FileWriter(f)){w.write(s);}
    }
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
}
