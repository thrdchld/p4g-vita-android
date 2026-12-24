package io.github.p4grecomp;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.file.Files;

public final class VitaModuleSymbolsTest {
    public static void main(String[] args) throws Exception {
        File root=Files.createTempDirectory("vita-module-symbols").toFile();
        File provider=new File(root,"provider.elf");
        File consumer=new File(root,"consumer.elf");
        writeElf(provider,"Provider",true,0x11110001L);
        writeElf(consumer,"Consumer",false,0x22220002L);
        File providerOut=new File(root,"provider");
        File consumerOut=new File(root,"consumer");
        VitaModuleSymbols.write(provider,providerOut);
        VitaModuleSymbols.write(consumer,consumerOut);
        String imports=new String(Files.readAllBytes(
            new File(consumerOut,"vita_imports.tsv").toPath()),"UTF-8");
        if(!imports.contains("Consumer")||!imports.contains("SceTest")||
           !imports.contains("0x11111111")||!imports.contains("0x81000190"))
            throw new AssertionError("Import table was not extracted: "+imports);
        VitaModuleSymbols.buildPlan(root);
        String plan=new String(Files.readAllBytes(
            new File(root,"vita_module_link_plan.tsv").toPath()),"UTF-8");
        if(!plan.contains("RESOLVED_MODULE_EXPORT")||!plan.contains("Provider")||
           !plan.contains("0x81000180"))
            throw new AssertionError("Cross-module NID link was not resolved: "+plan);
        System.out.println("PASS: app-side Vita ELF import/export extraction and cross-module NID plan.");
    }

    private static void writeElf(File file,String name,boolean provider,long moduleNid)throws Exception {
        try(RandomAccessFile out=new RandomAccessFile(file,"rw")) {
            out.setLength(0x700);
            out.seek(0); out.write(new byte[]{0x7f,'E','L','F',1,1,1,0});
            out.seek(18); w16(out,40);
            out.seek(24); w32(out,0x20);
            out.seek(28); w32(out,52);
            out.seek(42); w16(out,32); w16(out,2);
            out.seek(52);
            w32(out,1); w32(out,0x100); w32(out,0x81000000L); w32(out,0);
            w32(out,0x400); w32(out,0x400); w32(out,5); w32(out,1);
            w32(out,1); w32(out,0x500); w32(out,0x82000000L); w32(out,0);
            w32(out,0x100); w32(out,0x100); w32(out,6); w32(out,1);
            out.seek(0x122); w16(out,0x0101);
            out.seek(0x124); out.write(name.getBytes("US-ASCII"));
            out.seek(0x144); w32(out,provider?0x200:0x100);
            w32(out,provider?0x220:0x100);
            w32(out,provider?0x100:0x200);
            w32(out,provider?0x100:0x234);
            w32(out,moduleNid);
            out.seek(0x164); w32(out,0x80);

            out.seek(0x510); out.write("SceTest".getBytes("US-ASCII")); out.write(0);
            out.seek(0x520); w32(out,0x11111111);
            out.seek(0x524); w32(out,provider?0x81000180L:0x81000190L);

            out.seek(0x200); w16(out,provider?0x20:0x34);
            w16(out,1); w16(out,0); w16(out,1); w16(out,0);
            if(provider) {
                out.seek(0x20C); w32(out,0xAABBCCDDL);
                w32(out,0x82000010L); w32(out,0x82000020L);
                w32(out,0); w32(out,0x82000024L);
            } else {
                out.seek(0x210); w32(out,0xAABBCCDDL);
                w32(out,0x82000010L);
                out.seek(0x21C); w32(out,0x82000020L);
                w32(out,0x82000024L);
            }
        }
    }
    private static void w16(RandomAccessFile out,int v)throws Exception {
        out.write(v&255);out.write((v>>>8)&255);
    }
    private static void w32(RandomAccessFile out,long v)throws Exception {
        w16(out,(int)v);w16(out,(int)(v>>>16));
    }
}
