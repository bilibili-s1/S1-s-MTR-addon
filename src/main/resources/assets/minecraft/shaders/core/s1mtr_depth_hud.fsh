#version 150

uniform sampler2D Sampler0;
// x = 投影矩阵 m22, y = 投影矩阵 m32（与 CPU 侧判定同一组参数）
uniform vec2 S1mtrDepthParams;

in vec2 texCoord0;
out vec4 fragColor;

void main() {
    float d = texture(Sampler0, texCoord0).r;
    // 天空：纯白
    if (d >= 0.99999) {
        fragColor = vec4(1.0, 1.0, 1.0, 1.0);
        return;
    }
    // 窗口深度 → 视空间前向距离，与 CPU 判定/旧灰度图完全同口径
    float ndcZ = d * 2.0 - 1.0;
    float denom = S1mtrDepthParams.x + ndcZ;
    float dist = abs(denom) > 1.0e-6 ? (S1mtrDepthParams.y / denom) : 64.0;
    float t = clamp(dist / 64.0, 0.0, 1.0);
    float g = pow(t, 0.6) * (215.0 / 255.0);
    fragColor = vec4(g, g, g, 1.0);
}
