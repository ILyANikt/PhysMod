#version 150

// Fullscreen triangle via gl_VertexID (core profile empty VAO, zero VBO).
// Vertex IDs 0, 1, 2 -> NDC (-1,-1), (3,-1), (-1,3) -> UV (0,0), (2,0), (0,2).
out vec2 vUv;

void main() {
    vec2 corner = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
    vUv = corner;
    gl_Position = vec4(corner * 2.0 - 1.0, 0.0, 1.0);
}
