// Compile the same bytecode that runs on the reference JVM, including standalone xcmp results.
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.teavm.asm.ClassReader;
import org.teavm.asm.ClassWriter;
import org.teavm.asm.Opcodes;
import org.teavm.asm.tree.ClassNode;
import org.teavm.asm.tree.InsnNode;
import org.teavm.asm.tree.MethodInsnNode;
import org.teavm.tooling.TeaVMTargetType;
import org.teavm.tooling.TeaVMTool;
import org.teavm.vm.TeaVMOptimizationLevel;

public class CompileComparisons {
    public static void main(String[] args) throws Exception {
        // javac doesn't expose xcmpl/xcmpg as int expressions. Replace calls with identical
        // stack signatures before either VM sees the fixture, retaining javac's branch frames.
        var opcodes = Map.of("fcmpl", Opcodes.FCMPL, "fcmpg", Opcodes.FCMPG,
                "dcmpl", Opcodes.DCMPL, "dcmpg", Opcodes.DCMPG);
        var path = Path.of("Comparisons.class");
        var cls = new ClassNode();
        new ClassReader(Files.readAllBytes(path)).accept(cls, 0);
        cls.methods.removeIf(method -> opcodes.containsKey(method.name));
        for (var method : cls.methods) {
            for (var insn : method.instructions.toArray()) {
                if (insn instanceof MethodInsnNode call && call.owner.equals(cls.name)
                        && opcodes.containsKey(call.name)) {
                    method.instructions.set(call, new InsnNode(opcodes.get(call.name)));
                }
            }
        }
        var writer = new ClassWriter(0);
        cls.accept(writer);
        Files.write(path, writer.toByteArray());

        for (var target : new TeaVMTargetType[] { TeaVMTargetType.WEBASSEMBLY_GC, TeaVMTargetType.JAVASCRIPT }) {
            var tool = new TeaVMTool();
            tool.setMainClass(cls.name);
            tool.setTargetType(target);
            tool.setTargetDirectory(new File("."));
            tool.setTargetFileName(target == TeaVMTargetType.JAVASCRIPT ? "test.cjs" : "test.wasm");
            tool.setFastDependencyAnalysis(true);
            tool.setOptimizationLevel(TeaVMOptimizationLevel.ADVANCED);
            tool.setStrict(true);
            tool.generate();
            var errors = tool.getProblemProvider().getSevereProblems();
            if (!errors.isEmpty()) {
                throw new AssertionError(target + " link failed: " + errors);
            }
        }
    }
}
