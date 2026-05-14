package gratis.anon.whistle

import android.util.Log
import androidx.exifinterface.media.ExifInterface

/**
 * Strips identifying EXIF tags from an image file in-place.
 *
 * Why we use AndroidX ExifInterface and not Glide / Bitmap re-encode:
 * - ExifInterface edits the file's metadata blocks in-place without re-encoding
 *   pixels, so the image bytes stay identical (no quality loss, no perceptible
 *   re-compression artefact, no telltale "this came from app X" signature).
 * - It runs on JPEG, PNG, WebP, and HEIF — every common case a source will hit.
 *
 * Tags we explicitly clear:
 * - GPS_* (all eight tags) — the obvious one. Even with location services off,
 *   some camera apps embed the last-known fix.
 * - Maker notes — vendor-specific blobs that often include the camera serial,
 *   firmware version, even the user's name on Samsung devices.
 * - Software, Make, Model — fingerprints the device.
 * - Author, copyright, owner-name, image description — anything that could
 *   identify the photographer.
 * - All datetimes (Original, Digitized, plain DateTime) and subseconds.
 *
 * We deliberately KEEP TAG_ORIENTATION because stripping it would silently
 * rotate the photo at the receiver end — a usability bug, and recipients
 * already know "submitted via Anon Whistle" so the orientation flag isn't
 * additional fingerprinting.
 */
object ExifStripper {

    private val SCRUB_TAGS = arrayOf(
        // GPS — the headline category
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_PROCESSING_METHOD,
        ExifInterface.TAG_GPS_AREA_INFORMATION,
        ExifInterface.TAG_GPS_DEST_LATITUDE,
        ExifInterface.TAG_GPS_DEST_LATITUDE_REF,
        ExifInterface.TAG_GPS_DEST_LONGITUDE,
        ExifInterface.TAG_GPS_DEST_LONGITUDE_REF,
        ExifInterface.TAG_GPS_DEST_BEARING,
        ExifInterface.TAG_GPS_DEST_BEARING_REF,
        ExifInterface.TAG_GPS_DEST_DISTANCE,
        ExifInterface.TAG_GPS_DEST_DISTANCE_REF,
        ExifInterface.TAG_GPS_IMG_DIRECTION,
        ExifInterface.TAG_GPS_IMG_DIRECTION_REF,
        ExifInterface.TAG_GPS_MAP_DATUM,
        ExifInterface.TAG_GPS_MEASURE_MODE,
        ExifInterface.TAG_GPS_SATELLITES,
        ExifInterface.TAG_GPS_SPEED,
        ExifInterface.TAG_GPS_SPEED_REF,
        ExifInterface.TAG_GPS_STATUS,
        ExifInterface.TAG_GPS_TRACK,
        ExifInterface.TAG_GPS_TRACK_REF,
        ExifInterface.TAG_GPS_VERSION_ID,
        ExifInterface.TAG_GPS_H_POSITIONING_ERROR,
        ExifInterface.TAG_GPS_DIFFERENTIAL,

        // Device fingerprints
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_MAKER_NOTE,
        ExifInterface.TAG_BODY_SERIAL_NUMBER,
        ExifInterface.TAG_LENS_MAKE,
        ExifInterface.TAG_LENS_MODEL,
        ExifInterface.TAG_LENS_SERIAL_NUMBER,
        ExifInterface.TAG_LENS_SPECIFICATION,
        ExifInterface.TAG_CAMERA_OWNER_NAME,

        // Author / description
        ExifInterface.TAG_ARTIST,
        ExifInterface.TAG_COPYRIGHT,
        ExifInterface.TAG_IMAGE_DESCRIPTION,
        ExifInterface.TAG_USER_COMMENT,
        ExifInterface.TAG_XMP,

        // Time
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME,
        ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME,
        ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_OFFSET_TIME_DIGITIZED,

        // Misc unique-to-this-shot fingerprints
        ExifInterface.TAG_IMAGE_UNIQUE_ID,
    )

    /**
     * Best-effort in-place strip. Returns true if EXIF was touched at all.
     * If the image format is unsupported by ExifInterface (e.g. SVG), returns
     * false — caller can decide whether to upload anyway.
     */
    fun stripInPlace(file: java.io.File): Boolean {
        return try {
            val exif = ExifInterface(file)
            var changed = false
            for (tag in SCRUB_TAGS) {
                if (exif.getAttribute(tag) != null) {
                    exif.setAttribute(tag, null)
                    changed = true
                }
            }
            if (changed) exif.saveAttributes()
            true
        } catch (t: Throwable) {
            // Most likely an unsupported format (PNG without an eXIf chunk, SVG,
            // a video pretending to be image/jpeg, etc.). We log + let the
            // caller decide whether to attach anyway.
            Log.w(AnonWhistleApp.TAG, "ExifStripper: could not process ${file.name}: ${t.message}")
            false
        }
    }
}
