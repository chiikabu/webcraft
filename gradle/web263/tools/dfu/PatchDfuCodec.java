import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.Attribute;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.TypePath;

public final class PatchDfuCodec {
    private static final String CODEC = "com/mojang/serialization/Codec";
    private static final String LAZY_CODEC = "com/mojang/serialization/LazyNamedCodec";
    private static final String OF_DESC =
        "(Lcom/mojang/serialization/Encoder;Lcom/mojang/serialization/Decoder;)Lcom/mojang/serialization/Codec;";
    private static final String LAZY_SUFFIX_DESC =
        "(Lcom/mojang/serialization/Encoder;Lcom/mojang/serialization/Decoder;Ljava/lang/Object;Ljava/lang/String;)Lcom/mojang/serialization/Codec;";
    private static final String MAP_DESC =
        "(Ljava/util/function/Function;Ljava/util/function/Function;)Lcom/mojang/serialization/Codec;";
    private static final String ENCODER_MAP_DESC =
        "(Ljava/util/function/Function;)Lcom/mojang/serialization/Encoder;";
    private static final String DECODER_MAP_DESC =
        "(Ljava/util/function/Function;)Lcom/mojang/serialization/Decoder;";

    public static void main(String[] args) throws IOException {
        Path dfuJar = Paths.get(args[0]);
        Path compiledDir = Paths.get(args[1]);
        Path outDir = Paths.get(args[2]);

        byte[] original;
        try (ZipFile zip = new ZipFile(dfuJar.toFile())) {
            ZipEntry entry = zip.getEntry(CODEC + ".class");
            if (entry == null) {
                throw new IllegalStateException("Missing " + CODEC + ".class in " + dfuJar);
            }
            try (InputStream in = zip.getInputStream(entry)) {
                original = in.readAllBytes();
            }
        }

        ClassReader reader = new ClassReader(original);
        ClassWriter writer = new ClassWriter(0);
        int[] patched = new int[1];

        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                    String signature, String[] exceptions) {
                MethodVisitor out = super.visitMethod(access, name, descriptor, signature, exceptions);
                if ("of".equals(name) && OF_DESC.equals(descriptor) && (access & Opcodes.ACC_STATIC) != 0) {
                    patched[0]++;
                    return replaceBody(out, mv -> {
                        mv.visitVarInsn(Opcodes.ALOAD, 0);
                        mv.visitVarInsn(Opcodes.ALOAD, 1);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, LAZY_CODEC, "of", OF_DESC, false);
                        mv.visitInsn(Opcodes.ARETURN);
                        mv.visitMaxs(2, 2);
                    });
                }
                if (MAP_DESC.equals(descriptor) && (access & Opcodes.ACC_STATIC) == 0) {
                    if ("xmap".equals(name)) {
                        patched[0]++;
                        return replaceMappedBody(out, "comap", "map", "[xmapped]");
                    }
                    if ("comapFlatMap".equals(name)) {
                        patched[0]++;
                        return replaceMappedBody(out, "comap", "flatMap", "[comapFlatMapped]");
                    }
                    if ("flatComapMap".equals(name)) {
                        patched[0]++;
                        return replaceMappedBody(out, "flatComap", "map", "[flatComapMapped]");
                    }
                    if ("flatXmap".equals(name)) {
                        patched[0]++;
                        return replaceMappedBody(out, "flatComap", "flatMap", "[flatXmapped]");
                    }
                }
                return out;
            }
        }, 0);

        if (patched[0] != 5) {
            throw new IllegalStateException("Expected to patch 5 DFU Codec methods, patched " + patched[0]);
        }

        Path codecOut = outDir.resolve(CODEC + ".class");
        Files.createDirectories(codecOut.getParent());
        Files.write(codecOut, writer.toByteArray());

        Path helperSrc = compiledDir.resolve(LAZY_CODEC + ".class");
        Path helperDst = outDir.resolve(LAZY_CODEC + ".class");
        Files.copy(helperSrc, helperDst, StandardCopyOption.REPLACE_EXISTING);
    }

    private static MethodVisitor replaceMappedBody(MethodVisitor out,
            String encoderMethod, String decoderMethod, String suffix) {
        return replaceBody(out, mv -> {
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, CODEC, encoderMethod, ENCODER_MAP_DESC, true);
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, CODEC, decoderMethod, DECODER_MAP_DESC, true);
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitLdcInsn(suffix);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, LAZY_CODEC, "of", LAZY_SUFFIX_DESC, false);
            mv.visitInsn(Opcodes.ARETURN);
            mv.visitMaxs(4, 3);
        });
    }

    private interface BodyEmitter {
        void emit(MethodVisitor mv);
    }

    private static MethodVisitor replaceBody(MethodVisitor out, BodyEmitter emitter) {
        return new MethodVisitor(Opcodes.ASM9) {
            @Override
            public void visitParameter(String name, int access) {
                out.visitParameter(name, access);
            }

            @Override
            public AnnotationVisitor visitAnnotationDefault() {
                return out.visitAnnotationDefault();
            }

            @Override
            public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                return out.visitAnnotation(descriptor, visible);
            }

            @Override
            public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath,
                    String descriptor, boolean visible) {
                return out.visitTypeAnnotation(typeRef, typePath, descriptor, visible);
            }

            @Override
            public void visitAnnotableParameterCount(int parameterCount, boolean visible) {
                out.visitAnnotableParameterCount(parameterCount, visible);
            }

            @Override
            public AnnotationVisitor visitParameterAnnotation(int parameter, String descriptor, boolean visible) {
                return out.visitParameterAnnotation(parameter, descriptor, visible);
            }

            @Override
            public void visitAttribute(Attribute attribute) {
                out.visitAttribute(attribute);
            }

            @Override
            public void visitCode() {
                out.visitCode();
                emitter.emit(out);
            }

            @Override
            public void visitEnd() {
                out.visitEnd();
            }
        };
    }
}
