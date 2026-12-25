#version 450

// Native 26.2-26.4 RenderPearl vertex shader for the mid/far GPU Heightfield DDA pass.
// Must stay in sync with ObliqueShaderSources.GL_HEIGHTFIELD_VERTEX.
// Renders a full-screen clip-space triangle and passes exact clip-space NDC to the fragment stage.

layout(location = 0) in vec3 Position;

layout(location = 0) out vec2 vNdc;

void main() {
    gl_Position = vec4(Position.xy, 0.0, 1.0);
    vNdc = Position.xy;
}
