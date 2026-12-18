package cn.net.rms.confluxmap.testsupport;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Reads a compiled class back with ASM for guards whose methods only run inside a rendering
 * client. The compiled artifact is what each Minecraft version builds; a match on the shared
 * source text would pass on every version alike.
 */
public final class BytecodeMethods {
    private BytecodeMethods() {
    }

    /**
     * Returns the simple names of every method invocation and field access in the methods of
     * {@code owner} named {@code methodName}, in bytecode order and merged across overloads.
     */
    public static List<String> trace(final Class<?> owner, final String methodName)
        throws IOException {
        final List<String> members = new ArrayList<>();
        final String internalName = owner.getName().replace('.', '/');
        try (InputStream input = owner.getClassLoader().getResourceAsStream(internalName + ".class")) {
            if (input == null) {
                throw new IllegalStateException("Could not load compiled class " + internalName);
            }
            new ClassReader(input).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                    final int access,
                    final String name,
                    final String descriptor,
                    final String signature,
                    final String[] exceptions
                ) {
                    return name.equals(methodName) ? new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(
                            final int opcode,
                            final String owner,
                            final String name,
                            final String descriptor,
                            final boolean isInterface
                        ) {
                            members.add(name);
                        }

                        @Override
                        public void visitFieldInsn(
                            final int opcode,
                            final String owner,
                            final String name,
                            final String descriptor
                        ) {
                            members.add(name);
                        }
                    } : null;
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        return members;
    }
}
