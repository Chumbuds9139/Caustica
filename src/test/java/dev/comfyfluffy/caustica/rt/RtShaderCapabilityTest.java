package dev.comfyfluffy.caustica.rt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * What the compiled shaders ask of a graphics card. The compiler does so by itself, a harmless line such as an integer
 * {@code dot} is enough, and a device that was made without the feature may do anything with such a shader.
 */
class RtShaderCapabilityTest {
    private static final int OP_CAPABILITY = 17;
    /** Numbers of SPIR-V's capabilities; each needs a feature that is switched on when the device is made. */
    private static final Set<Integer> ALLOWED = Set.of(
            1, // Shader
            9, // Float16
            11, // Int64
            22, // Int16
            49, // StorageImageExtendedFormats
            50, // ImageQuery
            4472, // RayQueryKHR
            4479, // RayTracingKHR
            5301, // ShaderNonUniform
            5302, // RuntimeDescriptorArray
            5307, // SampledImageArrayNonUniformIndexing
            5336, // RayTracingPositionFetchKHR
            5347, // PhysicalStorageBufferAddresses
            5383, // ShaderInvocationReorderNV, in world_ser_nv only
            5388); // ShaderInvocationReorderEXT, in world_ser only

    @Test
    void theShadersAskForNothingNew() throws Exception {
        Path one = Path.of(RtShaderCapabilityTest.class.getResource("/caustica/rt/world.rgen.spv").toURI());
        List<Path> shaders;
        try (Stream<Path> files = Files.list(one.getParent())) {
            shaders = files.filter(file -> file.toString().endsWith(".spv")).toList();
        }
        assertFalse(shaders.isEmpty());
        for (Path shader : shaders) {
            Set<Integer> asked = capabilities(shader);
            asked.removeAll(ALLOWED);
            assertEquals(Set.of(), asked, shader.getFileName() + " needs features the device is not asked for");
        }
    }

    private static Set<Integer> capabilities(Path shader) throws IOException {
        ByteBuffer words = ByteBuffer.wrap(Files.readAllBytes(shader)).order(ByteOrder.LITTLE_ENDIAN);
        Set<Integer> found = new TreeSet<>();
        // They come first, after a header of five words. An instruction starts with its number and its length.
        for (int at = 20; at < words.limit() && (words.getInt(at) & 0xFFFF) == OP_CAPABILITY;
                at += 4 * (words.getInt(at) >>> 16)) {
            found.add(words.getInt(at + 4));
        }
        return found;
    }
}
