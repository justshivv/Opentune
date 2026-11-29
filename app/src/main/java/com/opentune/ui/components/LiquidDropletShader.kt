package com.opentune.ui.components

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.asComposeRenderEffect

/**
 * The drop of glass the player's cover fills in through (see [liquidDroplet]), as a shader over
 * the cover's own layer: everything is worked out per pixel from a few numbers ([dropletFrame]),
 * so each frame sets those and draws, with no picture copied or made.
 *
 * Inside an outline that runs from a rippling circle to the cover's rounded square, the cover is
 * seen through a lens like the app's Liquid Glass (Glass.kt): flat in the middle, bending ever
 * harder toward the rim (a quarter circle's slope, as the glass's own lens has it), where the
 * light splits into a colour fringe. The rim is lit from the top left, with a softer catch light
 * opposite and a little shade just inside it, and while the drop is still empty a thin film of
 * light gives it a body. Outside the outline nothing is drawn.
 */
internal const val DROPLET_AGSL = """
uniform shader content;
uniform float2 size;
uniform float scale;
uniform float morph;
uniform float corner;
uniform float wobble;
uniform float phase;
uniform float fill;
uniform float bend;
uniform float chroma;
uniform float rim;

float outline(float2 p, float2 h, float r, float wob) {
    float2 q = abs(p) - h + float2(r);
    float d = length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - r;
    float a = atan(p.y, p.x);
    return d - wob * (0.6 * sin(3.0 * a + phase) + 0.4 * sin(5.0 * a - 1.7 * phase + 1.3));
}

float2 inside(float2 s) {
    float m = min(corner * 0.3, min(size.x, size.y) * 0.5);
    return clamp(s, float2(m), size - float2(m));
}

half4 main(float2 coord) {
    float2 c = size * 0.5;
    float2 p = coord - c;
    float2 h = c * scale;
    float m = min(h.x, h.y);
    float r = mix(m, min(corner * scale, m), morph);
    float wob = wobble * m;
    float d = outline(p, h, r, wob);
    float cover = clamp(0.5 - d, 0.0, 1.0);
    if (cover <= 0.0) {
        return half4(0.0);
    }
    float2 n = float2(outline(p + float2(1.0, 0.0), h, r, wob) - d, outline(p + float2(0.0, 1.0), h, r, wob) - d);
    float nl = length(n);
    n = nl > 0.0001 ? n / nl : float2(0.0);
    float band = max(bend * m, 1.0);
    float edge = clamp(1.0 + d / band, 0.0, 1.0);
    float lift = 1.0 - sqrt(max(1.0 - edge * edge, 0.0));
    float zoom = mix(1.0 / max(scale, 0.05), 1.0, 0.55);
    float2 s = c + p * zoom - n * lift * band * 1.1;
    float4 col;
    if (chroma > 0.001 && lift > 0.001) {
        float2 k = n * lift * band * 0.22 * chroma;
        float4 rc = float4(content.eval(inside(s + k)));
        float4 gc = float4(content.eval(inside(s)));
        float4 bc = float4(content.eval(inside(s - k)));
        col = float4(rc.r, gc.g, bc.b, gc.a);
    } else {
        col = float4(content.eval(inside(s)));
    }
    col = col * fill;
    float2 light = normalize(float2(-0.6, -0.8));
    float facing = max(dot(n, light), 0.0);
    float away = max(dot(n, -light), 0.0);
    float line = 1.0 - smoothstep(0.0, 2.5, -d);
    float glow = rim * clamp(line * (0.3 + 0.7 * facing) + pow(facing, 3.0) * lift * 0.9 + pow(away, 3.0) * lift * 0.45, 0.0, 1.0);
    float shade = rim * 0.2 * lift * (1.0 - facing);
    col = float4(col.rgb * (1.0 - shade), col.a);
    float film = rim * (1.0 - fill) * 0.08;
    col = col + float4(film) * (1.0 - col.a);
    col = col * (1.0 - glow) + float4(glow);
    return half4(col * cover);
}
"""

/** The uniforms [DROPLET_AGSL] is drawn with, for a cover [w] by [h] with corner [cornerPx], at [fr]. */
internal fun dropletUniforms(w: Float, h: Float, fr: DropletFrame, cornerPx: Float): List<Pair<String, FloatArray>> = listOf(
    "size" to floatArrayOf(w, h),
    "scale" to floatArrayOf(fr.scale),
    "morph" to floatArrayOf(fr.morph),
    "corner" to floatArrayOf(cornerPx),
    "wobble" to floatArrayOf(fr.wobble),
    "phase" to floatArrayOf(fr.phase),
    "fill" to floatArrayOf(fr.fill),
    "bend" to floatArrayOf(fr.bend),
    "chroma" to floatArrayOf(fr.chroma),
    "rim" to floatArrayOf(fr.rim),
)

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal object DropletShader {
    /** The drop's effect for this frame: [d]'s one shader, its uniforms set for [fr]. */
    fun effect(d: LiquidDroplet, w: Float, h: Float, fr: DropletFrame, cornerPx: Float): androidx.compose.ui.graphics.RenderEffect {
        val shader = d.shader as? RuntimeShader ?: RuntimeShader(DROPLET_AGSL).also { d.shader = it }
        for ((name, v) in dropletUniforms(w, h, fr, cornerPx)) {
            if (v.size == 2) shader.setFloatUniform(name, v[0], v[1]) else shader.setFloatUniform(name, v[0])
        }
        return android.graphics.RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
    }
}
