package memo.ios

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import memo.backend.CleanedImage
import memo.backend.EncodedImage
import memo.backend.MAX_IMAGE
import memo.backend.PreparedImage
import memo.backend.THUMB_MIN_BYTES
import memo.backend.THUMB_SIDE
import memo.ui.BackendException
import org.jetbrains.skia.Image
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.UIKit.UIColor
import platform.UIKit.UIGraphicsImageRenderer
import platform.UIKit.UIGraphicsImageRendererFormat
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation
import platform.UIKit.UIImagePNGRepresentation

internal fun decodeIosBitmap(bytes: ByteArray): ImageBitmap? =
    try {
        Image.makeFromEncoded(bytes).toComposeImageBitmap()
    } catch (_: Throwable) {
        null
    }

private fun fit(width: Double, height: Double, side: Int): Pair<Double, Double> {
    val scale = minOf(1.0, side.toDouble() / max(width, height))
    return max(1.0, (width * scale).roundToInt().toDouble()) to max(1.0, (height * scale).roundToInt().toDouble())
}

/**
 * Decodes via UIKit (applying EXIF rotation automatically and supporting HEIC/JPEG/PNG/WebP),
 * optionally downscales to `side`, and encodes to JPEG or PNG with white backing for JPEG alpha.
 */
@OptIn(ExperimentalForeignApi::class)
private fun reencode(bytes: ByteArray, side: Int?, mime: String, quality: Double): ByteArray {
    val uiImage =
        UIImage.imageWithData(bytes.toNSData())
            ?: throw BackendException("bad_image", "This file is not a supported image.")
    val (origW, origH) =
        uiImage.size.useContents {
            (width * uiImage.scale) to (height * uiImage.scale)
        }
    if (origW <= 0.0 || origH <= 0.0) {
        throw BackendException("bad_image", "This file is not a supported image.")
    }
    val (targetW, targetH) = if (side != null) fit(origW, origH, side) else (origW to origH)
    val format =
        UIGraphicsImageRendererFormat.defaultFormat().apply {
            scale = 1.0
            opaque = mime != "image/png"
        }
    val renderer = UIGraphicsImageRenderer(size = CGSizeMake(targetW, targetH), format = format)
    val rendered =
        renderer.imageWithActions { ctx ->
            val rect = CGRectMake(0.0, 0.0, targetW, targetH)
            if (mime != "image/png") {
                UIColor.whiteColor.setFill()
                ctx?.fillRect(rect)
            }
            uiImage.drawInRect(rect)
        }
    val encoded =
        if (mime == "image/png") {
            UIImagePNGRepresentation(rendered)
        } else {
            UIImageJPEGRepresentation(rendered, quality)
        }
    return encoded?.toByteArray() ?: throw BackendException("bad_image", "The image cannot be encoded.")
}

/** `maxSide` downscales larger images (null: keep size). GIFs are kept as they are. */
internal fun prepareIosImage(input: ByteArray, maxSide: Int?, clean: (ByteArray) -> CleanedImage): PreparedImage {
    if (input.size > MAX_IMAGE) throw BackendException("too_large", "Images can be at most 25 MB.")
    val original =
        try {
            clean(input)
        } catch (e: BackendException) {
            if (e.code != "malformed") throw e
            clean(reencode(input, maxSide, "image/jpeg", 0.9))
        }
    var image = original.encoded
    val tooLarge = maxSide != null && max(image.width, image.height) > maxSide
    if (image.mime != "image/gif" && (original.orientation != 1 || tooLarge)) {
        val outMime = if (image.mime == "image/png") "image/png" else "image/jpeg"
        image = clean(reencode(input, maxSide, outMime, 0.9)).encoded
    }
    var thumb: EncodedImage? = null
    if (max(image.width, image.height) > THUMB_SIDE || image.bytes.size > THUMB_MIN_BYTES) {
        thumb = clean(reencode(image.bytes, THUMB_SIDE, "image/jpeg", 0.8)).encoded
    }
    return PreparedImage(image, thumb)
}
