package dev.sixik.unigui.backend.minecraft_impl;

import com.mojang.blaze3d.pipeline.GlslCompiler;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.util.ShaderCompileException;
import dev.sixik.unigui.api.backend.UniGuiLogger;
import dev.sixik.unigui.api.backend.UniGuiRuntime;
import dev.sixik.unigui.impl.render.shaders.GlslInterfaceLocations;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Custom UniGUI shader compilation for Minecraft 26.4.1.
 *
 * <p>26.4.1 no longer accepts a RenderPipeline and ShaderSource in GpuDevice.compilePipeline.
 * UniGUI therefore compiles GLSL to SPIR-V itself, reflects the modules, and supplies the
 * RenderPearl CreateInfo structure. This adapter is deliberately version-local.</p>
 */
final class UiCustomPipeline {
    private static final UniGuiLogger LOGGER = UniGuiRuntime.logger(UiCustomPipeline.class);
    private static final Map<RenderPipeline, CompiledRenderPipeline> COMPILED = new IdentityHashMap<>();

    private final String name;
    private final Identifier shader;
    private final String vertex;
    private final String fragment;
    private final ShaderSource source;
    private final Function<MinecraftUiBlend, RenderPipeline> factory;
    private final Map<MinecraftUiBlend, RenderPipeline> pipelines = new EnumMap<>(MinecraftUiBlend.class);
    private boolean failed;
    private boolean announced;

    UiCustomPipeline(String name, Identifier shader, String vertex, String fragment,
                     Function<MinecraftUiBlend, RenderPipeline> factory) {
        this.name = name;
        this.shader = shader;
        GlslInterfaceLocations.Result located = GlslInterfaceLocations.assign(vertex, fragment);
        this.vertex = located.vertex();
        this.fragment = located.fragment();
        this.source = new ShaderSource() {
            @Override
            public @Nullable String getShader(Identifier id, ShaderType type) {
                if (!UiCustomPipeline.this.shader.equals(id)) return null;
                return type == ShaderType.VERTEX ? UiCustomPipeline.this.vertex
                        : UiCustomPipeline.this.fragment;
            }

            @Override
            public CachedIncludeSource getInclude(Identifier id) {
                return CachedIncludeSource.createError("UniGUI shader " + shader + " has no includes (" + id + ")");
            }

            @Override
            public void close() {
            }
        };
        this.factory = factory;
    }

    static boolean enabled(String enabledProperty) {
        return !"false".equalsIgnoreCase(System.getProperty(enabledProperty));
    }

    static @Nullable CompiledRenderPipeline compiled(RenderPipeline pipeline) {
        return COMPILED.get(pipeline);
    }

    static GpuBuffer staticVertices(String label, float... values) {
        ByteBuffer data = MemoryUtil.memAlloc(values.length * Float.BYTES);
        try {
            for (float value : values) data.putFloat(value);
            data.flip();
            return RenderSystem.getDevice().createBuffer(() -> label, GpuBuffer.USAGE_VERTEX, data);
        } finally {
            MemoryUtil.memFree(data);
        }
    }

    static String projectionVertex(String source, String owner) {
        String block = "layout(std140) uniform Projection {\n    mat4 ProjMat;\n};";
        String patched = source
                .replace("#version 150", "#version 330")
                .replace("uniform mat4 ModelViewMat;\nuniform mat4 ProjMat;", block)
                .replace("ProjMat * ModelViewMat * ", "ProjMat * ");
        if (!patched.contains(block) || patched.contains("ModelViewMat") || !patched.contains("#version 330")) {
            throw new IllegalStateException(owner + " vertex shader changed; update its pipeline patch");
        }
        return patched;
    }

    boolean usable() {
        return !failed;
    }

    @Nullable RenderPipeline get(MinecraftUiBlend blend) {
        if (failed) return null;
        try {
            RenderPipeline pipeline = pipelines.computeIfAbsent(blend, factory);
            CompiledRenderPipeline compiled = COMPILED.get(pipeline);
            if (compiled == null || compiled.isClosed()) {
                compiled = compile(pipeline);
                if (compiled == null) {
                    fail("pipeline " + pipeline.getLocation() + " failed to compile", null);
                    return null;
                }
                COMPILED.put(pipeline, compiled);
            }
            return pipeline;
        } catch (RuntimeException failure) {
            fail("pipeline setup failed", failure);
            return null;
        }
    }

    private CompiledRenderPipeline compile(RenderPipeline pipeline) {
        GpuDevice device = RenderSystem.getDevice();
        try (GlslCompiler compiler = new GlslCompiler()) {
            ByteBuffer vertexSpv = compiler.compileToSpv(
                    pipeline.getLocation() + "_vertex", vertex, ShaderType.VERTEX,
                    pipeline.getShaderDefines(), source, device.getDeviceInfo());
            ByteBuffer fragmentSpv = compiler.compileToSpv(
                    pipeline.getLocation() + "_fragment", fragment, ShaderType.FRAGMENT,
                    pipeline.getShaderDefines(), source, device.getDeviceInfo());

            try (SpvModule vertexModule = device.createSpvModule(
                         pipeline.getLocation() + "_vertex", vertexSpv, ShaderType.VERTEX, "main");
                 SpvModule fragmentModule = device.createSpvModule(
                         pipeline.getLocation() + "_fragment", fragmentSpv, ShaderType.FRAGMENT, "main")) {
                SpvModule.Reflection vertexReflection = vertexModule.reflect();
                List<CompiledRenderPipeline.CreateInfo.VertexBuffer> vertexBuffers = new ArrayList<>();
                List<CompiledRenderPipeline.CreateInfo.AttribBinding> attributes = new ArrayList<>();
                VertexFormat format = pipeline.getVertexFormatBinding(0);
                vertexBuffers.add(new CompiledRenderPipeline.CreateInfo.VertexBuffer(
                        0, format.getVertexSize(), format.getStepRate()));
                for (SpvModule.Reflection.InterfaceVariable input : vertexReflection.inputs()) {
                    VertexFormatElement element = format.getElements().stream()
                            .filter(candidate -> candidate.name().equals(input.name()))
                            .findFirst()
                            .orElseThrow(() -> new IllegalStateException(
                                    "No vertex element named '" + input.name() + "' in " + pipeline.getLocation()));
                    attributes.add(new CompiledRenderPipeline.CreateInfo.AttribBinding(
                            0, input.location(), element.offset(), element.format()));
                }

                List<CompiledRenderPipeline.CreateInfo.Uniform> uniforms = reflectUniforms(
                        pipeline, vertexModule, fragmentModule);
                int pushConstantSize = Math.max(
                        vertexModule.reflect().pushConstants().stream().mapToInt(SpvModule.Reflection.PushConstant::size).max().orElse(0),
                        fragmentModule.reflect().pushConstants().stream().mapToInt(SpvModule.Reflection.PushConstant::size).max().orElse(0));

                // RenderPass compatibility is supplied by the active target in the next adapter layer.
                // The simple one-color layout is the initial compile target for ordinary UniGUI UI passes.
                var subpass = com.mojang.renderpearl.api.pipeline.RenderPassLayout.simple(
                        "unigui_" + pipeline.getLocation(), GpuFormat.RGBA8_UNORM, 1).subpass(0);
                var info = new CompiledRenderPipeline.CreateInfo(
                        pipeline.getLocation().toString(),
                        List.of(vertexModule, fragmentModule),
                        vertexBuffers,
                        attributes,
                        uniforms,
                        pushConstantSize,
                        pipeline.getDepthStencilState(),
                        pipeline.getPolygonMode(),
                        pipeline.isCull(),
                        pipeline.getColorTargetStates(),
                        pipeline.getPrimitiveTopology(),
                        subpass);
                return device.compilePipeline(info).finishCompile();
            }
        } catch (ShaderCompileException exception) {
            throw new IllegalStateException("Unable to compile UniGUI shader " + pipeline.getLocation(), exception);
        }
    }

    private static List<CompiledRenderPipeline.CreateInfo.Uniform> reflectUniforms(
            RenderPipeline pipeline, SpvModule vertex, SpvModule fragment) {
        List<BindGroupLayout.UniformDescription> descriptions =
                BindGroupLayout.flattenUniforms(pipeline.getBindGroupLayouts());
        List<CompiledRenderPipeline.CreateInfo.Uniform> result = new ArrayList<>();
        appendUniforms(result, descriptions, vertex.reflect().descriptors());
        appendUniforms(result, descriptions, fragment.reflect().descriptors());
        return result;
    }

    private static void appendUniforms(
            List<CompiledRenderPipeline.CreateInfo.Uniform> output,
            List<BindGroupLayout.UniformDescription> descriptions,
            List<SpvModule.Reflection.Descriptor> descriptors) {
        for (SpvModule.Reflection.Descriptor descriptor : descriptors) {
            BindGroupLayout.UniformDescription description = descriptions.stream()
                    .filter(candidate -> candidate.name().equals(descriptor.name()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException(
                            "No bind-group layout entry for shader resource '" + descriptor.name() + "'"));
            UniformType type = description.type();
            GpuFormat format = description.gpuFormat();
            output.add(new CompiledRenderPipeline.CreateInfo.Uniform(
                    descriptor.name(), descriptor.inputAttachmentIndex(), descriptor.binding(), type, format));
        }
    }

    void releaseAfterFrame() {
        if (pipelines.isEmpty()) return;
        RenderSystem.queueFencedTask(() -> {
            for (RenderPipeline pipeline : pipelines.values()) {
                CompiledRenderPipeline compiled = COMPILED.remove(pipeline);
                if (compiled != null) compiled.close();
            }
            pipelines.clear();
        });
    }

    void drawn() {
        if (announced) return;
        announced = true;
        LOGGER.info("UniGUI {} use RenderPipeline ({} backend)", name,
                RenderSystem.getDevice().getDeviceInfo().backendName());
    }

    void fail(String reason, @Nullable Throwable failure) {
        failed = true;
        if (failure == null) LOGGER.error("UniGUI {} pipeline disabled: {}", name, reason);
        else LOGGER.error("UniGUI " + name + " pipeline disabled: " + reason, failure);
    }
}
