//#if MC>=12109
#version 330
//#endif
//#if MC>=260300
#extension GL_ARB_separate_shader_objects : require
//#endif
//#if MC<=12105
//$$ #version 150
//$$ // Before 1.21.6 uniforms were set one by one.
//$$ uniform mat4 ModelViewMat;
//$$ uniform mat4 ProjMat;
//#endif
//#if MC<=12105 || MC>=12111

//#endif
//#if MC==12108
//$$ #version 150
//#endif
//#if MC>=12108 && MC<=12109
//$$ // Must match fog.fsh's block, which before 1.21.11 ends with a line width.
//#endif
//#if MC>=12108
layout(std140) uniform DynamicTransforms {
    mat4 ModelViewMat;
//#endif
    //#if MC>=260300
    mat4 TextureMat;
    //#endif
    //#if MC>=12108
    vec4 ColorModulator;
    vec3 ModelOffset;
    //#endif
    //#if MC>=12108 && MC<=260200
    //$$ mat4 TextureMat;
    //#endif
    //#if MC>=12108 && MC<=12109
    //$$ float LineWidth;
    //#endif
//#if MC>=12108
};
layout(std140) uniform Projection {
    mat4 ProjMat;
};

//#endif
//#if MC>=260300
layout(location = 0) in vec3 Position;
layout(location = 1) in vec2 UV0;
layout(location = 2) in vec4 Color;
//#endif
//#if MC<=260200
//$$ in vec3 Position;
//$$ in vec2 UV0;
//$$ in vec4 Color;
//#endif

//#if MC>=260300
layout(location = 0) out vec2 maskUv;
layout(location = 1) out vec4 params;
//#endif
//#if MC<=260200
//$$ out vec2 maskUv;
//$$ out vec4 params;
//#endif

void main() {
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
    maskUv = UV0;
    params = Color;
}
