//#if MC>=12109
#version 330
//#endif
//#if MC>=260300
#extension GL_ARB_separate_shader_objects : require
//#endif
//#if MC<=12108
//$$ #version 150
//#endif
//#if MC<=260200
//$$
//#endif

// Conflux. Shares Diorama's fog.vsh UV/colour interface.
// Sampler0 is the surface, Sampler1 is the matching full-resolution tile.
uniform sampler2D Sampler0;
uniform sampler2D Sampler1;
//#if MC>=260300
layout(location = 0) in vec2 maskUv;
layout(location = 1) in vec4 params;
layout(location = 0) out vec4 fragColor;
//#endif
//#if MC<=260200
//$$ in vec2 maskUv;
//$$ in vec4 params;
//$$ out vec4 fragColor;
//#endif

void main() {
    // See BalancedSurface.params. Neighbouring tiles encode the same centre on a common grid.
    ivec3 code = ivec3(round(params.rgb * 255.0));
    vec2 center = (vec2(code.rg) - 96.0) / 60.0;
    float radius = float(code.b >> 4) / 8.0;
    float fade = 1.0 - smoothstep(radius * 0.5, radius, distance(maskUv, center));
    // Avoid a hard, moving square boundary while adjacent tiles are still baking.
    float edge = 1.0;
    if ((code.b & 1) != 0) edge = min(edge, maskUv.x);
    if ((code.b & 2) != 0) edge = min(edge, maskUv.y);
    if ((code.b & 4) != 0) edge = min(edge, 1.0 - maskUv.x);
    if ((code.b & 8) != 0) edge = min(edge, 1.0 - maskUv.y);
    vec4 base = texture(Sampler0, maskUv);
    vec4 detail = texture(Sampler1, maskUv);
    float weight = min(fade, smoothstep(0.0, 1.0/16.0, edge)) * detail.a;
    float baseWeight = base.a * (1.0 - weight);
    float coverage = weight + baseWeight;
    if (coverage <= 0.0) discard;
    fragColor = vec4((detail.rgb * weight + base.rgb * baseWeight) / coverage, coverage * params.a);
}
