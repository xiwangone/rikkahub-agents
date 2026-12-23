package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.os.Build
import android.graphics.Rect
import android.webkit.MimeTypeMap
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.io.File
import java.io.FileOutputStream
import me.rerere.common.http.optString
import me.rerere.common.http.intParamError
import me.rerere.common.http.optInt
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.ai.tools.ToolErrors

/** Max integer zoom for `show_image`'s optional scale (output PNG is w*scale x h*scale). */
internal const val MAX_SHOW_IMAGE_SCALE = 8

/** Long-edge cap for the rendered crop/zoom output, aligned with the in-app image cap. */
internal const val MAX_SHOW_IMAGE_LONG_EDGE = 2048

/** Total-pixel cap for the rendered output (2048 x 2048), so a tall image cannot slip past the long-edge cap alone. */
internal const val MAX_SHOW_IMAGE_PIXELS = 2048L * 2048L

/** Maximum number of source pixels materialised by a full-image decode fallback. */
internal const val MAX_SHOW_IMAGE_DECODE_PIXELS = 2048L * 2048L

/** Pixel bounds after mapping a crop to a sampled full-image decode. */
internal data class ShowImageDecodeCrop(val left: Int, val top: Int, val right: Int, val bottom: Int)

/**
 * Smallest power-of-two sample size whose decoded dimensions fit [maxPixels].
 * Returns null for invalid dimensions/caps rather than risking an unbounded decode.
 */
internal fun showImageDecodeSampleSize(
    width: Int,
    height: Int,
    maxPixels: Long = MAX_SHOW_IMAGE_DECODE_PIXELS,
): Int? {
    if (width <= 0 || height <= 0 || maxPixels <= 0) return null
    var sampleSize = 1
    while (decodedDimension(width, sampleSize).toLong() * decodedDimension(height, sampleSize) > maxPixels) {
        if (sampleSize > Int.MAX_VALUE / 2) return null
        sampleSize *= 2
    }
    return sampleSize
}

private fun decodedDimension(source: Int, sampleSize: Int): Int =
    ((source.toLong() + sampleSize - 1) / sampleSize).toInt()

/** Maps source-image crop coordinates onto the conservatively rounded sampled bitmap bounds. */
internal fun showImageDecodeCrop(
    transform: ShowImageTransform,
    sampleSize: Int,
    decodedWidth: Int,
    decodedHeight: Int,
): ShowImageDecodeCrop? {
    if (sampleSize <= 0 || decodedWidth <= 0 || decodedHeight <= 0) return null
    val rightInSource = transform.x.toLong() + transform.w
    val bottomInSource = transform.y.toLong() + transform.h
    val left = transform.x / sampleSize
    val top = transform.y / sampleSize
    val right = ((rightInSource + sampleSize - 1) / sampleSize).coerceAtMost(decodedWidth.toLong()).toInt()
    val bottom = ((bottomInSource + sampleSize - 1) / sampleSize).coerceAtMost(decodedHeight.toLong()).toInt()
    val emptyCrop = right <= left || bottom <= top
    if (left < 0 || top < 0 || emptyCrop) return null
    return ShowImageDecodeCrop(left, top, right, bottom)
}

/**
 * Crop/zoom requested through `show_image`'s optional parameters (pure data so the
 * validation and the envelope label are unit-testable without Android bitmaps).
 */
internal data class ShowImageTransform(
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
    val scale: Int,
) {
    val label: String get() = "crop=$x,$y,$w,$h;scale=$scale"
}

/** Result of validating `show_image`'s crop_* / scale parameters. */
internal sealed class ShowImageTransformResult {
    /** No crop and scale 1: display the original file as-is. */
    data object None : ShowImageTransformResult()

    data class Ok(val transform: ShowImageTransform) : ShowImageTransformResult()

    data class Error(val code: String, val message: String) : ShowImageTransformResult()
}

/**
 * Validates the optional crop_* / scale args against the decoded image size.
 *
 * - All four crop_* must be given together (partial crop is an error).
 * - Crop rectangle must be inside the image (0-based px); otherwise the error message
 *   carries the actual width/height so the caller can correct the coordinates.
 * - scale is an integer 1..[MAX_SHOW_IMAGE_SCALE]; without a crop it zooms the whole image.
 */
internal fun parseShowImageTransform(
    cropX: Int?,
    cropY: Int?,
    cropW: Int?,
    cropH: Int?,
    scale: Int?,
    imageWidth: Int,
    imageHeight: Int,
): ShowImageTransformResult {
    val given = listOf(cropX, cropY, cropW, cropH).count { it != null }
    if (given != 0 && given != 4) {
        return ShowImageTransformResult.Error(
            "crop_incomplete",
            "crop_x, crop_y, crop_w and crop_h must all be given together (got $given of 4)",
        )
    }
    val s = scale ?: 1
    if (s !in 1..MAX_SHOW_IMAGE_SCALE) {
        return ShowImageTransformResult.Error(
            "invalid_scale",
            "scale must be an integer between 1 and $MAX_SHOW_IMAGE_SCALE (got $s)",
        )
    }
    if (imageWidth <= 0 || imageHeight <= 0) {
        return ShowImageTransformResult.Error("decode_failed", "could not read the image dimensions")
    }
    if (given == 0) {
        if (s == 1) return ShowImageTransformResult.None
        outputSizeError(imageWidth, imageHeight, s)?.let { return it }
        return ShowImageTransformResult.Ok(ShowImageTransform(0, 0, imageWidth, imageHeight, s))
    }
    val x = cropX ?: 0
    val y = cropY ?: 0
    val w = cropW ?: 0
    val h = cropH ?: 0
    cropRectError(x, y, w, h, imageWidth, imageHeight)?.let { return it }
    outputSizeError(w, h, s)?.let { return it }
    return ShowImageTransformResult.Ok(ShowImageTransform(x, y, w, h, s))
}

/** Structured error when the crop rectangle is not fully inside the image; null when it fits. */
private fun cropRectError(
    x: Int,
    y: Int,
    w: Int,
    h: Int,
    imageWidth: Int,
    imageHeight: Int,
): ShowImageTransformResult.Error? {
    val originValid = x >= 0 && y >= 0 && w > 0 && h > 0
    val fitsInside = x <= imageWidth - w && y <= imageHeight - h
    if (originValid && fitsInside) return null
    return ShowImageTransformResult.Error(
        "crop_out_of_bounds",
        "crop x=$x y=$y w=$w h=$h is outside the ${imageWidth}x${imageHeight} image",
    )
}

/** Structured error when the scaled output would exceed the long-edge / total-pixel caps; null when it fits. */
private fun outputSizeError(w: Int, h: Int, scale: Int): ShowImageTransformResult.Error? {
    val outW = w.toLong() * scale
    val outH = h.toLong() * scale
    if (maxOf(outW, outH) <= MAX_SHOW_IMAGE_LONG_EDGE && outW * outH <= MAX_SHOW_IMAGE_PIXELS) return null
    return ShowImageTransformResult.Error(
        "output_too_large",
        "scaled output ${outW}x$outH exceeds the ${MAX_SHOW_IMAGE_LONG_EDGE}px long-edge / " +
            "$MAX_SHOW_IMAGE_PIXELS pixel cap; crop a smaller region or use a smaller scale",
    )
}

/**
 * `show_image` — display an image file inline in the chat (in-app or Telegram).
 *
 * Closes the gap where the LLM could enumerate / read files but couldn't *show* the
 * user a picture from disk. Returns a `UIMessagePart.Image(url = "file://...")` plus a
 * structured envelope with width/height/size for the LLM's own context.
 *
 * In-app chat:  the file:// URL renders inline in the assistant's message bubble.
 * Telegram bot: the existing reply pump in handleIncoming surfaces image parts to
 *               Telegram as photos automatically.
 *
 * Optional crop_x/crop_y/crop_w/crop_h + scale crops and zooms a region into a PNG under
 * cacheDir/image-crops and returns that instead — lets the model zoom into a screenshot.
 *
 * Path arg accepts:
 *  - `~/foo.png` (workspace tilde-expanded by [AgentWorkspace])
 *  - `/sdcard/Pictures/...` (any user-visible path)
 *  - any path PathSafetyGuard allows
 *
 * No approval required — same risk profile as `take_screenshot`, which is also
 * see the `UIMessagePart.Image` directly. Text-only models additionally get
 * `visible_to_you: false` and a `note` pointing them at OCR, so they don't confabulate a
 * description from `width`/`height` alone.
 */
fun showImageTool(
    context: Context,
    modelCanSeeImages: Boolean = true,
): Tool = Tool(
    name = "show_image",
    description = "Display an image file inline in the chat (Telegram: sends as a real photo). Use when the user wants to see an image at a known path, or after take_photo/take_screenshot to surface the result. Path accepts ~ or absolute. Supported: PNG, JPEG, WebP, GIF, BMP. Optional crop_x/crop_y/crop_w/crop_h (pixels) and scale (1-8) crop and zoom a region into a PNG saved in the app cache — use to inspect a small part of a screenshot.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject {
                    put("type", "string")
                    put("description", "Absolute path or ~/... to an image file")
                })
                put("crop_x", buildJsonObject {
                    put("type", "integer")
                    put("description", "Left edge (px) of the crop region; give all four crop_* together")
                })
                put("crop_y", buildJsonObject {
                    put("type", "integer")
                    put("description", "Top edge (px) of the crop region")
                })
                put("crop_w", buildJsonObject {
                    put("type", "integer")
                    put("description", "Crop width (px)")
                })
                put("crop_h", buildJsonObject {
                    put("type", "integer")
                    put("description", "Crop height (px)")
                })
                put("scale", buildJsonObject {
                    put("type", "integer")
                    put("description", "Integer zoom 1-$MAX_SHOW_IMAGE_SCALE applied after crop (default 1, nearest-neighbor-safe bilinear)")
                })
            },
            required = listOf("path"),
        )
    },
    execute = { input ->
        val params = input.jsonObjectOrNull
        val rawPath = params?.optString("path")
        if (rawPath.isNullOrBlank()) {
            return@Tool listOf(UIMessagePart.Text(
                ToolErrors.envelopeFor(error = "missing_path", message = "path is required").toString()
            ))
        }
        val path = AgentWorkspace.expand(rawPath)
        PathSafetyGuard.check(path)?.let { v ->
            return@Tool listOf(UIMessagePart.Text(fmErrEnvelope(v.code, v.detail)))
        }
        val file = File(path)
        if (!file.exists() || !file.isFile) {
            return@Tool listOf(UIMessagePart.Text(fmErrEnvelope("not_found", "File not found: $rawPath")))
        }
        val ext = file.extension.lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: ""
        if (!mime.startsWith("image/")) {
            return@Tool listOf(UIMessagePart.Text(fmErrEnvelope(
                "not_an_image",
                "File extension '$ext' is not a recognised image type — supported: png, jpg, jpeg, webp, gif, bmp",
            )))
        }
        for (key in listOf("crop_x", "crop_y", "crop_w", "crop_h", "scale")) {
            params?.intParamError(key)?.let { err ->
                return@Tool listOf(UIMessagePart.Text(
                    ToolErrors.envelopeFor(error = "invalid_argument", message = err).toString(),
                ))
            }
        }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }.onFailure {
            return@Tool listOf(UIMessagePart.Text(
                ToolErrors.envelopeFor(error = "decode_failed", message = "could not read the image dimensions").toString(),
            ))
        }
        val transform =
            when (
                val r = parseShowImageTransform(
                    cropX = params?.optInt("crop_x"),
                    cropY = params?.optInt("crop_y"),
                    cropW = params?.optInt("crop_w"),
                    cropH = params?.optInt("crop_h"),
                    scale = params?.optInt("scale"),
                    imageWidth = opts.outWidth,
                    imageHeight = opts.outHeight,
                )
            ) {
                ShowImageTransformResult.None -> null
                is ShowImageTransformResult.Error ->
                    return@Tool listOf(UIMessagePart.Text(
                        ToolErrors.envelopeFor(error = r.code, message = r.message).toString(),
                    ))
                is ShowImageTransformResult.Ok -> r.transform
            }
        if (transform == null) {
            val envelope = buildShowImageEnvelope(
                path = file.absolutePath,
                mime = mime,
                sizeBytes = file.length(),
                width = opts.outWidth,
                height = opts.outHeight,
                modelCanSeeImages = modelCanSeeImages,
            )
            return@Tool listOf(
                UIMessagePart.Image(url = "file://${file.absolutePath}"),
                UIMessagePart.Text(envelope),
            )
        }
        renderCroppedImage(
            context = context,
            file = file,
            transform = transform,
            sourceWidth = opts.outWidth,
            sourceHeight = opts.outHeight,
            modelCanSeeImages = modelCanSeeImages,
        )
    },
)

/** Crops/scales [file] per [transform], writes a PNG under cacheDir/image-crops and returns the tool parts. */
private fun renderCroppedImage(
    context: Context,
    file: File,
    transform: ShowImageTransform,
    sourceWidth: Int,
    sourceHeight: Int,
    modelCanSeeImages: Boolean,
): List<UIMessagePart> {
    val decodedBitmaps = mutableListOf<Bitmap>()
    fun track(bitmap: Bitmap): Bitmap {
        if (decodedBitmaps.none { it === bitmap }) decodedBitmaps += bitmap
        return bitmap
    }
    var output: File? = null
    try {
        // Decode only the requested region at full resolution when possible.
        val region = runCatching {
            file.inputStream().use { input ->
                // newInstance(InputStream) 需 API 31；低版本用带 boolean 的重载
                val decoder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    BitmapRegionDecoder.newInstance(input)
                } else {
                    @Suppress("DEPRECATION")
                    BitmapRegionDecoder.newInstance(input, false)
                }
                decoder?.decodeRegion(
                    Rect(transform.x, transform.y, transform.x + transform.w, transform.y + transform.h),
                    BitmapFactory.Options(),
                )
            }
        }.getOrNull()

        val cropped = if (region != null) {
            track(region)
        } else {
            // A full-image fallback must never materialise the source at native size.
            val sampleSize = showImageDecodeSampleSize(sourceWidth, sourceHeight)
                ?: return decodeFailure("image dimensions cannot be decoded safely")
            val base = runCatching {
                BitmapFactory.decodeFile(
                    file.absolutePath,
                    BitmapFactory.Options().apply { inSampleSize = sampleSize },
                )
            }.getOrNull()?.let(::track)
                ?: return decodeFailure("could not decode the image within the pixel limit")
            val bounds = showImageDecodeCrop(transform, sampleSize, base.width, base.height)
                ?: return decodeFailure("could not map the requested crop to the sampled image")
            track(
                Bitmap.createBitmap(
                    base,
                    bounds.left,
                    bounds.top,
                    bounds.right - bounds.left,
                    bounds.bottom - bounds.top,
                ),
            )
        }
        val scaled = track(
            if (cropped.width == transform.w * transform.scale && cropped.height == transform.h * transform.scale) {
                cropped
            } else {
                Bitmap.createScaledBitmap(cropped, transform.w * transform.scale, transform.h * transform.scale, true)
            },
        )
        val dir = File(context.cacheDir, "image-crops").apply { mkdirs() }
        val out = File(dir, "crop_${System.currentTimeMillis()}_${java.util.UUID.randomUUID()}.png")
        output = out
        val written = runCatching {
            FileOutputStream(out).use { fos -> scaled.compress(Bitmap.CompressFormat.PNG, 100, fos) }
        }.getOrDefault(false)
        if (!written || out.length() == 0L) {
            out.delete()
            return listOf(UIMessagePart.Text(
                ToolErrors.envelopeFor(error = "write_failed", message = "could not write the cropped image").toString(),
            ))
        }
        val envelope = buildShowImageEnvelope(
            path = out.absolutePath,
            mime = "image/png",
            sizeBytes = out.length(),
            width = scaled.width,
            height = scaled.height,
            modelCanSeeImages = modelCanSeeImages,
            sourcePath = file.absolutePath,
            transform = transform.label,
        )
        return listOf(
            UIMessagePart.Image(url = "file://${out.absolutePath}"),
            UIMessagePart.Text(envelope),
        )
    } catch (_: OutOfMemoryError) {
        output?.delete()
        return decodeFailure("image could not be decoded within available memory")
    } finally {
        decodedBitmaps.forEach { bitmap ->
            if (!bitmap.isRecycled) runCatching { bitmap.recycle() }
        }
    }
}

private fun decodeFailure(message: String): List<UIMessagePart> = listOf(
    UIMessagePart.Text(ToolErrors.envelopeFor(error = "decode_failed", message = message).toString()),
)

/**
 * Builds the `show_image` result envelope (the text part the LLM reads). Extracted as a
 * pure function so it's unit-testable without Android's BitmapFactory.
 *
 * Vision models get the envelope unchanged — `success` + the file metadata — because they
 * see the `UIMessagePart.Image` directly. Text-only models additionally get
 * `visible_to_you: false` and a `note` pointing them at OCR, so they don't confabulate a
 * description from `width`/`height` alone. When the image was cropped/zoomed,
 * sourcePath/transform are included so the caller can tell the output is a derived crop.
 */
internal fun buildShowImageEnvelope(
    path: String,
    mime: String,
    sizeBytes: Long,
    width: Int,
    height: Int,
    modelCanSeeImages: Boolean,
    sourcePath: String? = null,
    transform: String? = null,
): String = buildJsonObject {
    put("success", true)
    put("path", path)
    put("mime", mime)
    put("size_bytes", sizeBytes)
    put("width", width)
    put("height", height)
    if (sourcePath != null) put("source_path", sourcePath)
    if (transform != null) put("transform", transform)
    if (!modelCanSeeImages) {
        put("visible_to_you", false)
        put(
            "note",
            "The image is now displayed to the user, but the current model has no " +
                "vision capability — you cannot see its contents. Do not describe or " +
                "guess what the image shows. To read it, OCR or otherwise process the " +
                "file at `path` (e.g. `tesseract <path> stdout` via termux_run_command, if " +
                "the Termux tools are enabled).",
        )
    }
}.toString()
