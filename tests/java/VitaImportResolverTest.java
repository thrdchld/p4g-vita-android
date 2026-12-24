package io.github.p4grecomp;

import java.io.File;
import java.io.FileWriter;
import java.nio.file.Files;
import java.util.Map;

public final class VitaImportResolverTest {
    public static void main(String[] args) throws Exception {
        File root=Files.createTempDirectory("vita-import-resolver").toFile();
        File game=new File(root,"game"); game.mkdirs();
        File output=new File(root,"analysis"); output.mkdirs();
        File db=new File(root,"nid-db"); db.mkdirs();
        write(new File(output,"eboot.elf"),"ELF");
        write(new File(output,"modules.tsv"),
            "status\tinput\telf\tsource_bytes\tfunctions\ttrapped\timports\n"+
            "ANALYZED\teboot.bin\teboot.elf\t100\t10\t0\t2\n");
        write(new File(output,"recomp_funcs.c"),
            "void boot(void){vita_hle_nid_12345678();vita_hle_nid_87654321();}\n");
        File imports=new File(output,"recomp_funcs_imports"); imports.mkdirs();
        write(new File(imports,"vita_hle_nid_12345678.c"),
            "void vita_hle_nid_12345678(void) { }\n");
        write(new File(imports,"vita_hle_nid_87654321.c"),
            "void vita_hle_nid_87654321(void) { }\n");

        Map<String,String> parsed=VitaImportResolver.parseUniqueNames(
            "      memcpy                                        0x12345678\n"+
            "      (unresolved)                                  0x87654321\n");
        if (!"vita_hle_memcpy".equals(parsed.get("vita_hle_nid_12345678")))
            throw new AssertionError("Known NID was not mapped.");
        if (parsed.containsKey("vita_hle_nid_87654321"))
            throw new AssertionError("Unresolved NID must remain numeric.");

        VitaImportResolver.Result result=VitaImportResolver.resolve(game,output,db,(log,a)->{
            if(a.length!=3||!"funcs".equals(a[0])||!a[2].equals(db.getAbsolutePath()))
                throw new AssertionError("Resolver did not call funcs with the NID DB.");
            try(FileWriter w=new FileWriter(log)){w.write(
                "      memcpy                                        0x12345678\n"+
                "      (unresolved)                                  0x87654321\n");}
            return 0;
        },(pct,detail)->{});
        String generated=new String(Files.readAllBytes(new File(output,"recomp_funcs.c").toPath()),"UTF-8");
        if(!generated.contains("vita_hle_memcpy")||generated.contains("vita_hle_nid_12345678"))
            throw new AssertionError("Generated C was not rewritten.");
        if(!new File(imports,"vita_hle_memcpy.c").isFile()||
           new File(imports,"vita_hle_nid_12345678.c").exists())
            throw new AssertionError("Import stub file was not renamed.");
        if(!generated.contains("vita_hle_nid_87654321"))
            throw new AssertionError("Unresolved import was incorrectly renamed.");
        if(result.resolvedSymbols!=1||result.remainingSymbols!=1||result.failed!=0)
            throw new AssertionError("Unexpected resolution counts: "+result.summary());
        System.out.println("PASS: existing C output gets NID names without rerunning discovery or emit.");
    }

    private static void write(File f,String value)throws Exception{
        File p=f.getParentFile(); if(p!=null)p.mkdirs();
        try(FileWriter w=new FileWriter(f)){w.write(value);}
    }
}
