package com.orderassistant.photos

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary

/** Stands in for the Ollama vision model in integration tests: returns [answer], or throws when it is null. */
class FakeSpotter : Spotter {
    var answer: SpotAnswer? = SpotAnswer(null, false, emptyList())
    val calls = mutableListOf<List<String>>()

    override fun spot(customerJpeg: ByteArray, products: List<ProductPhoto>, unpictured: List<Pair<String, String>>, caption: String?): SpotAnswer {
        calls += products.map { it.code } + unpictured.map { it.first }
        return answer ?: throw VisionUnavailableException("vision down")
    }

    companion object {
        /** A small real PNG, so the resizer can read it. */
        fun png(width: Int = 40, height: Int = 30): ByteArray {
            val img = java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB)
            img.createGraphics().apply { color = java.awt.Color.RED; fillRect(0, 0, width, height); dispose() }
            return java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(img, "png", it) }.toByteArray()
        }
    }
}

@TestConfiguration
class FakeSpotterConfig {
    @Bean @Primary fun fakeSpotter() = FakeSpotter()
}
