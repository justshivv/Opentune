package com.opentune.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The drop of glass's shader: it compiles, and every uniform it declares is the one set each frame. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = android.app.Application::class)
class LiquidDropletShaderTest {
    @Test fun theShaderCompiles() {
        // Robolectric's native graphics compile the shader with Skia, as the phone does: a broken one is refused...
        assertThrows(IllegalArgumentException::class.java) { android.graphics.RuntimeShader("half4 main(float2 p) { return nonsense; }") }
        // ...and this one isn't, and takes every uniform the frame sets.
        val shader = android.graphics.RuntimeShader(DROPLET_AGSL)
        for ((name, v) in dropletUniforms(300f, 300f, dropletFrame(0.4f), 28f)) {
            if (v.size == 2) shader.setFloatUniform(name, v[0], v[1]) else shader.setFloatUniform(name, v[0])
        }
        android.graphics.RenderEffect.createRuntimeShaderEffect(shader, "content")
    }

    @Test fun everyDeclaredUniformIsSet() {
        val declared = Regex("""uniform\s+(float2?|half4?|shader)\s+(\w+)\s*;""").findAll(DROPLET_AGSL)
            .filter { it.groupValues[1] != "shader" }.map { it.groupValues[2] }.toSet()
        val set = dropletUniforms(1f, 1f, dropletFrame(0f), 0f).map { it.first }.toSet()
        assertEquals(declared, set)
        // size is the only pair.
        dropletUniforms(1f, 1f, dropletFrame(0f), 0f).forEach { (name, v) -> assertEquals(name, if (name == "size") 2 else 1, v.size) }
    }
}
