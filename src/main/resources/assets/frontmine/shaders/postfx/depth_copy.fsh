#version 150

// Copies hardware depth buffer into a GL_R32F color texture so depth-aware passes avoid
// GL_DEPTH24_STENCIL8 / GL_DEPTH32F_STENCIL8 blit mismatches across drivers and mods.
uniform sampler2D uMainDepth;

in vec2 vUv;
out float fragDepth;

void main() {
    fragDepth = texture(uMainDepth, vUv).r;
}
