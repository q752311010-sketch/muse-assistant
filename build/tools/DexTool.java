import brut.androlib.src.SmaliBuilder;
import com.android.tools.smali.baksmali.Baksmali;
import com.android.tools.smali.baksmali.BaksmaliOptions;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.writer.builder.DexBuilder;
import com.android.tools.smali.dexlib2.writer.io.FileDataStore;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * smali 补丁工具：借 apktool_2.12.1.jar 内置的 baksmali/smali 库（无 CLI main，
 * 故写此薄封装）。只做 dex <-> smali，不碰 Manifest/资源。
 * 用法：
 *   DexTool dis <classes.dex> <输出目录> [api=34]
 *   DexTool asm <smali目录> <输出.dex> [api=34]
 * 编译：javac -cp apktool.jar -d <classes> DexTool.java
 * 运行：java -cp apktool.jar:<classes> DexTool ...
 */
public class DexTool {
    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: DexTool dis|asm <in> <out> [api]");
            System.exit(2);
        }
        int api = args.length > 3 ? Integer.parseInt(args[3]) : 34;
        if ("dis".equals(args[0])) {
            File dex = new File(args[1]);
            File outDir = new File(args[2]);
            // apktool 内置 dexlib2 的泛型/InnerClasses 被裁剪，直接用 DexBackedDexFile 构造
            DexBackedDexFile dexFile = new DexBackedDexFile(
                    new Opcodes(api, -1), Files.readAllBytes(dex.toPath()), 0);
            BaksmaliOptions opts = new BaksmaliOptions();
            opts.localsDirective = true;
            int jobs = Math.max(1, Runtime.getRuntime().availableProcessors());
            Baksmali.disassembleDexFile(dexFile, outDir, jobs, opts);
            System.out.println("disassembled " + dex + " -> " + outDir);
        } else if ("asm".equals(args[0])) {
            Path dir = new File(args[1]).toPath();
            File outDex = new File(args[2]);
            List<Path> files;
            try (Stream<Path> walk = Files.walk(dir)) {
                files = walk.filter(p -> p.toString().endsWith(".smali"))
                        .collect(Collectors.toList());
            }
            Collections.sort(files);
            DexBuilder builder = new DexBuilder(new Opcodes(api, -1));
            SmaliBuilder smali = new SmaliBuilder(dir.toFile(), api);
            for (Path p : files) {
                String rel = dir.relativize(p).toString();
                smali.buildFile(rel, builder);
            }
            if (outDex.getParentFile() != null) outDex.getParentFile().mkdirs();
            builder.writeTo(new FileDataStore(outDex));
            System.out.println("assembled " + files.size() + " smali files -> " + outDex
                    + " (" + outDex.length() + " bytes)");
        } else {
            System.err.println("unknown mode " + args[0]);
            System.exit(2);
        }
    }
}
