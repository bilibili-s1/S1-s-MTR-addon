#version 150

uniform sampler2D Sampler0;

in vec2 texCoord0;
in float s1mtrViewDepth;

out vec4 fragColor;

void main() {
    // 保留 cutout 镂空形状：完全透明的像素丢弃
    if (texture(Sampler0, texCoord0).a < 0.1) {
        discard;
    }
    // 灰度深度：近处黑、远处白（200 格归一化，与 HUD 灰度深度图同向）
    float gray = clamp(s1mtrViewDepth / 200.0, 0.0, 1.0);
    fragColor = vec4(gray, gray, gray, 1.0);
}
