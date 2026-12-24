package io.github.p4grecomp;

import java.io.*;
import java.util.*;

public final class VitaBatchAnalyzerTest {
    public static void main(String[] args) throws Exception {
        File root=new File(args[0]); File out=new File(args[1]); root.mkdirs(); out.mkdirs();
        File main=new File(root,"eboot.bin"); write(main,"SELF");
        File plugin=new File(root,"sce_module/test.suprx"); write(plugin,"SELF");
        File encrypted=new File(root,"sce_module/encrypted.suprx"); write(encrypted,"SELF");
        File plain=new File(root,"sce_module/plain.elf"); write(plain,"ELF");
        VitaGameInstaller.Result inventory=new VitaGameInstaller.Result();
        inventory.modules.add("sce_module/test.suprx");
        inventory.modules.add("sce_module/encrypted.suprx");
        inventory.modules.add("sce_module/plain.elf");
        List<String> commands=new ArrayList<>();
        VitaBatchAnalyzer.Result result=VitaBatchAnalyzer.run(root,out,new File(out,"latest.log"),
            inventory,main,(log,a)->{
                String cmd=a[0];
                if(cmd.equals("info")) {
                    String kind=new File(a[1]).getName().contains("encrypted")
                        ? "SELF with encrypted segments"
                        : new File(a[1]).getName().endsWith(".elf") ? "ELF32" : "SELF with no encrypted segments";
                    try(FileWriter w=new FileWriter(log,true)){w.write(kind+"\n");}
                } else if(cmd.equals("extract")) {
                    write(new File(a[2]),"ELF");
                } else if(cmd.equals("emit")) {
                    write(new File(a[2]),"/* generated C */");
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
        check(new File(out,"modules.tsv").isFile(),"manifest missing");
        check(commands.stream().noneMatch(s->s.contains("encrypted")&&s.startsWith("cover")),"encrypted module entered decoder");
        check(commands.stream().filter(s->s.startsWith("emit:")).count()==3,"expected three emit commands");
        System.out.println("PASS: main-first batch analysis, SELF extraction, ELF module, encrypted-module skip, metrics and manifest");
    }
    private static void write(File f,String s)throws Exception{
        File p=f.getParentFile(); if(p!=null)p.mkdirs();
        try(FileWriter w=new FileWriter(f)){w.write(s);}
    }
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
}
