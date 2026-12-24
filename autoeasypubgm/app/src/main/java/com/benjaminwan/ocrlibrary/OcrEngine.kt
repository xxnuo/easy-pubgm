package com.benjaminwan.ocrlibrary

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap

class OcrEngine(context: Context, numThread: Int = 2) {
    companion object {
        const val DET_MODEL = "models/PP-OCRv6_det_small.onnx"
        const val CLS_MODEL = "models/ch_ppocr_mobile_v2.0_cls_mobile.onnx"
        const val REC_MODEL = "models/PP-OCRv6_rec_small.onnx"
        const val KEYS_NAME = "models/ppocrv6_dict.txt"

        @Volatile
        private var nativeLibrariesLoaded = false

        @Synchronized
        private fun ensureNativeLibrariesLoaded() {
            if (nativeLibrariesLoaded) return
            System.loadLibrary("onnxruntime")
            System.loadLibrary("RapidOcr")
            nativeLibrariesLoaded = true
        }
    }

    init {
        ensureNativeLibrariesLoaded()
        val ok = init(
            context.applicationContext.assets,
            numThread,
            DET_MODEL,
            CLS_MODEL,
            REC_MODEL,
            KEYS_NAME,
        )
        if (!ok) {
            throw IllegalStateException("Failed to initialize Rapid OCR (pp-ocrv6)")
        }
    }

    external fun init(
        assetManager: AssetManager,
        numThread: Int,
        detName: String,
        clsName: String,
        recName: String,
        keysName: String,
    ): Boolean

    external fun detect(
        input: Bitmap,
        output: Bitmap,
        padding: Int,
        maxSideLen: Int,
        boxScoreThresh: Float,
        boxThresh: Float,
        unClipRatio: Float,
        doAngle: Boolean,
        mostAngle: Boolean,
    ): OcrResult

    external fun benchmark(input: Bitmap, loop: Int): Double
}
