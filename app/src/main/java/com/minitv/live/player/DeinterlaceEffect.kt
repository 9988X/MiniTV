package com.minitv.live.player

import android.content.Context
import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram

@UnstableApi
internal object DeinterlaceEffect : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        try {
            Program(useHdr)
        } catch (error: GlUtil.GlException) {
            throw VideoFrameProcessingException(error)
        }

    private class Program(useHdr: Boolean) : BaseGlShaderProgram(useHdr, 1) {
        private val shader = GlProgram(VERTEX, FRAGMENT).apply {
            setBufferAttribute("aPosition", GlUtil.getNormalizedCoordinateBounds(), 4)
        }

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            shader.setFloatUniform("uHeight", inputHeight.toFloat())
            return Size(inputWidth, inputHeight)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            shader.use()
            shader.setSamplerTexIdUniform("uFrame", inputTexId, 0)
            shader.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        }

        override fun release() {
            try {
                shader.delete()
            } catch (error: GlUtil.GlException) {
                throw VideoFrameProcessingException(error)
            } finally {
                super.release()
            }
        }
    }

    private const val VERTEX = """
        attribute vec4 aPosition;
        varying vec2 vTexCoord;

        void main() {
            gl_Position = aPosition;
            vTexCoord = aPosition.xy * 0.5 + 0.5;
        }
    """

    // 保留上场，用相邻两条上场扫描线补齐下场，边界重复最近一条扫描线。
    private const val FRAGMENT = """
        precision highp float;
        uniform sampler2D uFrame;
        uniform float uHeight;
        varying vec2 vTexCoord;

        vec4 lineAt(float row) {
            return texture2D(uFrame, vec2(vTexCoord.x, 1.0 - (row + 0.5) / uHeight));
        }

        void main() {
            float row = uHeight - 1.0 - floor(gl_FragCoord.y);
            float upper = floor(row * 0.5) * 2.0;
            float last = floor((uHeight - 1.0) * 0.5) * 2.0;
            vec4 color = lineAt(upper);
            if (row > upper) {
                color = mix(color, lineAt(min(upper + 2.0, last)), 0.5);
            }
            gl_FragColor = color;
        }
    """
}
