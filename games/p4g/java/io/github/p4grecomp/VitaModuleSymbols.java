package io.github.p4grecomp;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Extracts Vita library/function NIDs from a module's bounded ELF import/export tables. */
final class VitaModuleSymbols {
    private static final long PT_LOAD = 1, PF_X = 1;
    private static final String EXPORT_HEADER =
        "module\tmodule_nid\tlibrary_nid\tlibrary\tfunction_nid\tfunction_address\n";
    private static final String IMPORT_HEADER =
        "module\tmodule_nid\tlibrary_nid\tlibrary\tfunction_nid\tstub_address\n";
    private static final String PLAN_HEADER =
        "importer\tlibrary_nid\tlibrary\tfunction_nid\tstub_address\tstatus\tprovider\tfunction_address\tcandidate_count\n";

    private VitaModuleSymbols() {}

    private static final class Segment {
        final long offset, va, fileSize, memorySize, flags;
        Segment(long offset, long va, long fileSize, long memorySize, long flags) {
            this.offset=offset; this.va=va; this.fileSize=fileSize;
            this.memorySize=memorySize; this.flags=flags;
        }
    }
    private static final class Symbol {
        String module, moduleNid, libraryNid, library, functionNid, address;
    }
    private static final class Elf {
        final RandomAccessFile in;
        final long length;
        final List<Segment> segments = new ArrayList<>();
        Segment executable;
        long moduleInfoOffset, moduleInfoFile, exportTop, exportEnd, importTop, importEnd;
        String name;
        String moduleNid;
        Elf(File file) throws IOException {
            in = new RandomAccessFile(file, "r");
            length = in.length();
            try {
                if (length < 52 || u32(0) != 0x464C457FL ||
                    u8(4)!=1 || u8(5)!=1 || u8(6)!=1 || u16(18)!=40)
                    throw new IOException("Expected ELF32 little-endian ARM module.");
                long entry=u32(24), phoff=u32(28);
                int phentsize=(int)u16(42), phnum=(int)u16(44);
                if(phentsize<32 || phnum==0 || phoff+(long)phentsize*phnum>length)
                    throw new IOException("Invalid ELF program-header table.");
                for(int i=0;i<phnum;i++) {
                    long p=phoff+(long)i*phentsize;
                    if(u32(p)!=PT_LOAD) continue;
                    long off=u32(p+4), va=u32(p+8), filesz=u32(p+16),
                         memsz=u32(p+20), flags=u32(p+24);
                    if(filesz>memsz || off+filesz>length || va+memsz>0x100000000L)
                        throw new IOException("Invalid PT_LOAD segment "+i+".");
                    Segment seg=new Segment(off,va,filesz,memsz,flags);
                    segments.add(seg);
                    if(executable==null && (flags&PF_X)!=0) executable=seg;
                }
                if(executable==null) throw new IOException("No executable PT_LOAD segment.");
                if((entry>>>30)!=0) throw new IOException("Module info outside segment 0 is unsupported.");
                moduleInfoOffset=entry&0x3FFFFFFFL;
                if(moduleInfoOffset+0x5C>executable.fileSize)
                    throw new IOException(".sce_module_info is outside executable PT_LOAD.");
                moduleInfoFile=executable.offset+moduleInfoOffset;
                int version=(int)u16(moduleInfoFile+2);
                if((version>>>8)!=1) throw new IOException("Unsupported .sce_module_info version.");
                byte[] raw=new byte[27];
                in.seek(moduleInfoFile+4); in.readFully(raw);
                int n=0; while(n<raw.length && raw[n]!=0)n++;
                name=new String(raw,0,n,StandardCharsets.US_ASCII);
                if(name.isEmpty()) name=fileNameFallback(file.getName());
                moduleNid=hex(u32(moduleInfoFile+0x34));
                exportTop=u32(moduleInfoFile+0x24); exportEnd=u32(moduleInfoFile+0x28);
                importTop=u32(moduleInfoFile+0x2C); importEnd=u32(moduleInfoFile+0x30);
                if(exportTop>exportEnd || importTop>importEnd ||
                   exportEnd>executable.fileSize || importEnd>executable.fileSize)
                    throw new IOException("Import/export table range outside executable PT_LOAD.");
            } catch(IOException | RuntimeException e) {
                try { in.close(); } catch(IOException ignored) {}
                throw e;
            }
        }
        long u8(long p)throws IOException {
            if(p<0 || p>=length) throw new IOException("ELF read outside file.");
            in.seek(p); return in.readUnsignedByte();
        }
        long u16(long p)throws IOException { return u8(p)|(u8(p+1)<<8); }
        long u32(long p)throws IOException {
            return u8(p)|(u8(p+1)<<8)|(u8(p+2)<<16)|(u8(p+3)<<24);
        }
        long vaToFile(long address,long size,boolean execOnly)throws IOException {
            if(address<0 || size<0 || address+size>0x100000000L)
                throw new IOException("Invalid Vita pointer 0x"+hex(address)+".");
            for(Segment seg:segments) {
                if(execOnly && (seg.flags&PF_X)==0) continue;
                long delta=address-seg.va;
                if(delta>=0 && delta+size<=seg.fileSize) return seg.offset+delta;
            }
            throw new IOException("Vita pointer 0x"+hex(address)+
                " is outside file-backed PT_LOAD segments.");
        }
        String readName(long address)throws IOException {
            if(address==0) return "";
            long off=vaToFile(address,1,false);
            Segment owner=null;
            for(Segment seg:segments) if(off>=seg.offset && off<seg.offset+seg.fileSize){owner=seg;break;}
            if(owner==null) throw new IOException("Invalid library-name pointer.");
            int max=(int)Math.min(256,owner.offset+owner.fileSize-off);
            byte[] raw=new byte[max]; in.seek(off); in.readFully(raw);
            int n=0;while(n<raw.length && raw[n]!=0)n++;
            return new String(raw,0,n,StandardCharsets.US_ASCII);
        }
        List<Symbol> entries(long start,long end,boolean importing)throws IOException {
            List<Symbol> result=new ArrayList<>();
            long p=start;
            while(p<end) {
                if(p+4>end) throw new IOException("Truncated module symbol table.");
                long entryFile=executable.offset+p;
                int size=(int)u16(entryFile);
                int min=importing?0x24:0x20;
                if(size<min || p+size>end) throw new IOException("Invalid module symbol entry size.");
                int count=(int)u16(entryFile+6);
                long libnid,nameptr,nidptr,addrptr;
                if(importing && size>=0x34) {
                    libnid=u32(entryFile+0x10); nameptr=u32(entryFile+0x14);
                    nidptr=u32(entryFile+0x1C); addrptr=u32(entryFile+0x20);
                } else {
                    libnid=u32(entryFile+0x0C); nameptr=u32(entryFile+0x10);
                    nidptr=u32(entryFile+0x14); addrptr=u32(entryFile+(importing?0x18:0x1C));
                }
                String library=nameptr==0?"":readName(nameptr);
                if(count>0) {
                    long nidFile=vaToFile(nidptr,(long)count*4,false);
                    long addrFile=vaToFile(addrptr,(long)count*4,false);
                    for(int i=0;i<count;i++) {
                        long nid=u32(nidFile+(long)i*4);
                        long rawAddress=u32(addrFile+(long)i*4);
                        long address=rawAddress&~1L;
                        if(address!=0) vaToFile(address,1,true);
                        Symbol s=new Symbol(); s.module=name; s.moduleNid=moduleNid;
                        s.libraryNid=hex(libnid); s.library=library;
                        s.functionNid=hex(nid); s.address=hex(address);
                        result.add(s);
                    }
                }
                p+=size;
            }
            return result;
        }
        void close()throws IOException { in.close(); }
    }

    static void write(File elf,File outputDir)throws IOException {
        Elf parsed=new Elf(elf);
        try {
            List<Symbol> exports=parsed.entries(parsed.exportTop,parsed.exportEnd,false);
            List<Symbol> imports=parsed.entries(parsed.importTop,parsed.importEnd,true);
            if(!outputDir.isDirectory() && !outputDir.mkdirs())
                throw new IOException("Cannot create module symbol output directory.");
            writeRows(new File(outputDir,"vita_exports.tsv"),EXPORT_HEADER,exports,true);
            writeRows(new File(outputDir,"vita_imports.tsv"),IMPORT_HEADER,imports,false);
        } finally { parsed.close(); }
    }

    static void buildPlan(File root)throws IOException {
        List<File> files=new ArrayList<>(); collect(root,files);
        List<Symbol> exports=new ArrayList<>(), imports=new ArrayList<>();
        for(File file:files) {
            boolean isExport="vita_exports.tsv".equals(file.getName());
            boolean isImport="vita_imports.tsv".equals(file.getName());
            if(!isExport&&!isImport)continue;
            List<String> lines=Files.readAllLines(file.toPath(),StandardCharsets.UTF_8);
            for(int i=1;i<lines.size();i++) {
                String[] c=lines.get(i).split("\t",-1);
                if(c.length<6)continue;
                Symbol s=new Symbol(); s.module=c[0]; s.moduleNid=c[1];
                s.libraryNid=c[2]; s.library=c[3]; s.functionNid=c[4]; s.address=c[5];
                (isExport?exports:imports).add(s);
            }
        }
        StringBuilder out=new StringBuilder(PLAN_HEADER);
        Map<String,Integer> counts=new HashMap<>();
        for(Symbol imp:imports) {
            List<Symbol> candidates=new ArrayList<>();
            String key=imp.libraryNid.toUpperCase(Locale.ROOT)+":"+imp.functionNid.toUpperCase(Locale.ROOT);
            for(Symbol exp:exports) {
                String expKey=exp.libraryNid.toUpperCase(Locale.ROOT)+":"+exp.functionNid.toUpperCase(Locale.ROOT);
                if(key.equals(expKey) && !imp.moduleNid.equalsIgnoreCase(exp.moduleNid))
                    candidates.add(exp);
            }
            Collections.sort(candidates,Comparator.comparing(s->s.module));
            String status,provider="",address="";
            if(candidates.size()==1) {
                status="RESOLVED_MODULE_EXPORT"; provider=candidates.get(0).module;
                address=candidates.get(0).address;
            } else if(candidates.size()>1) {
                status="AMBIGUOUS_EXPORT";
                StringBuilder names=new StringBuilder();
                for(Symbol s:candidates){if(names.length()>0)names.append(';');names.append(s.module);}
                provider=names.toString();
            } else status="UNRESOLVED_EXTERNAL";
            counts.put(status,counts.containsKey(status)?counts.get(status)+1:1);
            out.append(tsv(imp.module)).append('\t').append(imp.libraryNid).append('\t')
               .append(tsv(imp.library)).append('\t').append(imp.functionNid).append('\t')
               .append(imp.address).append('\t').append(status).append('\t')
               .append(tsv(provider)).append('\t').append(address).append('\t')
               .append(candidates.size()).append('\n');
        }
        writeText(new File(root,"vita_module_link_plan.tsv"),out.toString());
        StringBuilder summary=new StringBuilder("imports=").append(imports.size());
        List<String> keys=new ArrayList<>(counts.keySet()); Collections.sort(keys);
        for(String k:keys)summary.append(' ').append(k).append('=').append(counts.get(k));
        writeText(new File(root,"vita_module_link_plan_summary.txt"),summary.append('\n').toString());
    }

    private static void writeRows(File file,String header,List<Symbol> rows,boolean export)throws IOException {
        StringBuilder out=new StringBuilder(header);
        for(Symbol s:rows) out.append(tsv(s.module)).append('\t').append(s.moduleNid).append('\t')
            .append(s.libraryNid).append('\t').append(tsv(s.library)).append('\t')
            .append(s.functionNid).append('\t').append(s.address).append('\n');
        writeText(file,out.toString());
    }
    private static void collect(File dir,List<File> files)throws IOException {
        File[] children=dir.listFiles();
        if(children==null)throw new IOException("Cannot list "+dir);
        for(File f:children)if(f.isDirectory())collect(f,files);else if(f.isFile())files.add(f);
    }
    private static void writeText(File file,String value)throws IOException {
        File parent=file.getParentFile();
        if(parent!=null&&!parent.isDirectory()&&!parent.mkdirs())throw new IOException("Cannot create "+parent);
        Files.write(file.toPath(),value.getBytes(StandardCharsets.UTF_8));
    }
    private static String tsv(String s){return s==null?"":s.replace('\\','/').replace('\t',' ').replace('\r',' ').replace('\n',' ');}
    private static String hex(long v){return String.format(Locale.ROOT,"0x%08X",v);}
    private static String fileNameFallback(String n){return n.replaceAll("[^A-Za-z0-9_.-]","_");}
}
