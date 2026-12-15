package com.converter.alighttokeyflow

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.roundToLong

data class ConversionReport(
    val projectName: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val totalTimeMs: Long,
    val layerCount: Int,
    val mappedEffectsCount: Int,
    val unmappedEffects: List<String>,
    val warnings: List<String>
)

/**
 * Converts Alight Motion XML (<scene ...>) into a Keyflow (.kf) ZIP archive
 * containing manifest.json, project.json, and thumbnail.jpg.
 */
object AlightToKeyflowConverter {

    private data class Keyframe(val tNorm: Double, val value: String)

    private data class EffectData(
        val id: String,
        val properties: Map<String, Pair<String, String>> // name -> (type, value)
    )

    private data class SceneData(
        val title: String,
        val width: Int,
        val height: Int,
        val bgcolorHex: String,
        val totalTimeMs: Long,
        val fps: Int,
        val modifiedTimeMs: Long,
        val layers: List<AmLayer>
    )

    private sealed class AmLayer {
        abstract val id: String
        abstract val label: String
        abstract val startTimeMs: Long
        abstract val endTimeMs: Long
        abstract val hidden: Boolean
        abstract val blending: String?
        abstract val locationStatic: String?
        abstract val locationKfs: List<Keyframe>
        abstract val scaleStatic: String?
        abstract val scaleKfs: List<Keyframe>
        abstract val rotationStatic: String?
        abstract val rotationKfs: List<Keyframe>
        abstract val effects: List<EffectData>

        data class Shape(
            override val id: String,
            override val label: String,
            override val startTimeMs: Long,
            override val endTimeMs: Long,
            override val hidden: Boolean,
            override val blending: String?,
            override val locationStatic: String?,
            override val locationKfs: List<Keyframe>,
            override val scaleStatic: String?,
            override val scaleKfs: List<Keyframe>,
            override val rotationStatic: String?,
            override val rotationKfs: List<Keyframe>,
            override val effects: List<EffectData>,
            val shapeKind: String,
            val fillType: String,
            val fillColorHex: String?,
            val fillColorKfs: List<Keyframe>,
            val sizeVec: Pair<Double, Double>,
            val strokeWidth: Double,
            val strokeColorHex: String?
        ) : AmLayer()

        data class Text(
            override val id: String,
            override val label: String,
            override val startTimeMs: Long,
            override val endTimeMs: Long,
            override val hidden: Boolean,
            override val blending: String?,
            override val locationStatic: String?,
            override val locationKfs: List<Keyframe>,
            override val scaleStatic: String?,
            override val scaleKfs: List<Keyframe>,
            override val rotationStatic: String?,
            override val rotationKfs: List<Keyframe>,
            override val effects: List<EffectData>,
            val text: String,
            val fontSize: Double,
            val colorHex: String,
            val align: String,
            val wrapWidth: Int
        ) : AmLayer()

        data class EmbedScene(
            override val id: String,
            override val label: String,
            override val startTimeMs: Long,
            override val endTimeMs: Long,
            override val hidden: Boolean,
            override val blending: String?,
            override val locationStatic: String?,
            override val locationKfs: List<Keyframe>,
            override val scaleStatic: String?,
            override val scaleKfs: List<Keyframe>,
            override val rotationStatic: String?,
            override val rotationKfs: List<Keyframe>,
            override val effects: List<EffectData>,
            val childScene: SceneData?
        ) : AmLayer()

        data class Audio(
            override val id: String,
            override val label: String,
            override val startTimeMs: Long,
            override val endTimeMs: Long,
            override val hidden: Boolean,
            override val blending: String? = null,
            override val locationStatic: String? = null,
            override val locationKfs: List<Keyframe> = emptyList(),
            override val scaleStatic: String? = null,
            override val scaleKfs: List<Keyframe> = emptyList(),
            override val rotationStatic: String? = null,
            override val rotationKfs: List<Keyframe> = emptyList(),
            override val effects: List<EffectData> = emptyList(),
            val src: String
        ) : AmLayer()
    }

    private data class EffectSpec(val specId: String, val displayName: String)

    // Mapping table derived from Alight Motion XML & Keyflow 1.7.0 (build 41) project.json
    private val EFFECT_MAP: Map<String, EffectSpec> = mapOf(
        // Blur & Sharpen
        "com.alightcreative.effects.gaussianblur" to EffectSpec("gaussian_blur", "Gaussian Blur"),
        "com.alightcreative.effects.dblur" to EffectSpec("directional_blur", "Directional Blur"),
        "com.alightcreative.effects.boxblur3" to EffectSpec("fast_box_blur", "Fast Box Blur"),
        "com.alightcreative.effects.lensblur2" to EffectSpec("lens_blur", "Lens Blur"),
        "com.alightcreative.effects.zoomblur3" to EffectSpec("zoom_blur", "Zoom Blur"),
        "com.alightcreative.effects.spinblur2" to EffectSpec("radial_blur", "Radial Blur"),
        "com.alightcreative.effects.innerblur" to EffectSpec("inner_blur", "Inner Blur"),
        "com.alightcreative.effects.motionblur4" to EffectSpec("pixel_motion_blur", "Pixel Motion Blur"),
        "com.alightcreative.effects.chromaticzoomblur" to EffectSpec("defocus_prism", "Defocus Prism"),
        "com.alightcreative.effects.sharpen" to EffectSpec("sharpen", "Sharpen"),
        "com.alightcreative.effects.unsharpmask" to EffectSpec("unsharp_mask", "Unsharp Mask"),
        "com.alightcreative.effects.maskblur" to EffectSpec("compound_blur", "Compound Blur"),

        // Transform, Motion & Time
        "com.alightcreative.effects.oscillate3" to EffectSpec("oscillate", "Oscillate"),
        "com.alightcreative.effects.swing2" to EffectSpec("swing", "Swing"),
        "com.alightcreative.effects.spin" to EffectSpec("spin", "Spin"),
        "com.alightcreative.effects.shake2" to EffectSpec("camera_shake", "Camera Shake"),
        "com.alightcreative.effects.pulsate2" to EffectSpec("pulse_size", "Pulse Size"),
        "com.alightcreative.effects.transform" to EffectSpec("transform", "Transform"),
        "com.alightcreative.effects.timequant" to EffectSpec("posterize_time", "Posterize Time"),
        "com.alightcreative.effects.repeat.echokf" to EffectSpec("echo", "Echo"),

        // Color & Tone
        "com.alightcreative.effects.brightcont2" to EffectSpec("brightness_contrast", "Brightness/Contrast"),
        "com.alightcreative.effects.hueshift" to EffectSpec("hue_saturation", "Hue/Saturation"),
        "com.alightcreative.effects.exposure" to EffectSpec("gamma_exposure", "Gamma & Exposure"),
        "com.alightcreative.effects.invert" to EffectSpec("invert", "Invert"),
        "com.alightcreative.effects.colortemperature" to EffectSpec("color_temperature", "Color Temperature"),
        "com.alightcreative.effects.highlightshadow" to EffectSpec("shadow_highlight", "Highlights & Shadows"),
        "com.alightcreative.effects.palettemap" to EffectSpec("palette_map", "Palette Map"),
        "com.alightcreative.effects.posterize" to EffectSpec("posterize", "Posterize"),
        "com.alightcreative.effects.threshold" to EffectSpec("threshold", "Threshold"),
        "com.alightcreative.effects.satvib" to EffectSpec("vibrance", "Vibrance"),
        "com.alightcreative.effects.replacecolor" to EffectSpec("change_to_color", "Change to Color"),
        "com.alightcreative.effects.spectralmap" to EffectSpec("spectral_map", "Spectral Map"),
        "com.alightcreative.effects.vignette" to EffectSpec("vignette", "Vignette"),
        "com.alightcreative.effects.flicker2" to EffectSpec("flicker", "Flicker"),
        "com.alightcreative.solidcolor" to EffectSpec("fill", "Fill"),
        "com.alightcreative.effects.channelmap" to EffectSpec("channel_remap", "Channel Remap"),

        // Stylize, Glow & Edge
        "com.alightcreative.glow" to EffectSpec("glow", "Glow"),
        "com.alightcreative.inner-glow" to EffectSpec("inner_glow", "Inner Glow"),
        "com.alightcreative.effects.darkglow" to EffectSpec("dark_glow", "Dark Glow"),
        "com.alightcreative.effects.rays" to EffectSpec("rays", "Rays"),
        "com.alightcreative.effects.longshadow2" to EffectSpec("long_shadow", "Long Shadow"),
        "com.alightcreative.effects.radialshadow2" to EffectSpec("radial_shadow", "Radial Shadow"),
        "com.alightcreative.effects.findedges" to EffectSpec("find_edges", "Find Edges"),
        "com.alightcreative.effects.roughenedges" to EffectSpec("roughen_edges", "Roughen Edges"),
        "com.alightcreative.effects.electricedges" to EffectSpec("electric_edges", "Electric Edges"),
        "com.alightcreative.contour" to EffectSpec("contour_lines", "Contour Lines"),
        "com.alightcreative.contourgrad" to EffectSpec("contour_gradient", "Contour Gradient"),
        "com.alightcreative.effects.halftonedots" to EffectSpec("halftone", "Halftone"),
        "com.alightcreative.effects.pixelate2" to EffectSpec("pixelate", "Pixelate / LED"),
        "com.alightcreative.effects.bumpmap2" to EffectSpec("bump_map", "Bump Map"),
        "com.alightcreative.effects.ominoglass" to EffectSpec("liquid_glass", "Liquid Glass"),
        "com.alightcreative.effect.glass2" to EffectSpec("glass", "Glass"),
        "com.alightcreative.effects.streaks" to EffectSpec("linear_streaks", "Linear Streaks"),
        "com.alightcreative.effects.streaks-zoom" to EffectSpec("zoom_streaks", "Zoom Streaks"),
        "com.alightcreative.effects.streaks-spin" to EffectSpec("spin_streaks", "Spin Streaks"),

        // Distort, Warp & 360
        "com.alightcreative.effects.wavewarp2" to EffectSpec("wave_warp", "Wave Warp"),
        "com.alightcreative.effects.turbulentdisplace3" to EffectSpec("turbulent_displace", "Turbulent Displace"),
        "com.alightcreative.effects.pinchbulge2" to EffectSpec("bulge", "Bulge"),
        "com.alightcreative.effects.bendwarp" to EffectSpec("bend", "Bend"),
        "com.alightcreative.effects.curl" to EffectSpec("curl", "Curl"),
        "com.alightcreative.effects.pagecurl" to EffectSpec("page_turn", "Page Turn"),
        "com.alightcreative.effects.squeeze" to EffectSpec("squeeze", "Squeeze"),
        "com.alightcreative.effects.displacemap3" to EffectSpec("displacement_map", "Displacement Map"),
        "com.alightcreative.effects.displacemaprad" to EffectSpec("polar_displacement_map", "Polar Displacement Map"),
        "com.alightcreative.effects.circularripple2" to EffectSpec("circular_ripple", "Circular Ripple"),
        "com.alightcreative.effects.swirl4" to EffectSpec("swirl", "Swirl"),
        "com.alightcreative.effects.mirror" to EffectSpec("mirror", "Mirror"),
        "com.alightcreative.effects.kaleidoscope" to EffectSpec("kaleidoscope", "Kaleidoscope"),
        "com.alightcreative.effects.polar" to EffectSpec("warp_polar", "Warp Polar"),
        "com.alightcreative.effects.tile" to EffectSpec("motion_tile", "Motion Tile"),
        "com.alightcreative.effects.tileshift2" to EffectSpec("tile_shift", "Tile Shift"),
        "com.alightcreative.effects.tilerotate2" to EffectSpec("tile_rotate", "Tile Rotate"),
        "com.alightcreative.effects.hextile" to EffectSpec("hexagon_tiling", "Hexagon Tiling"),
        "com.alightcreative.effects.hexrotate" to EffectSpec("hexagon_tile_rotate", "Hexagon Tile Rotate"),
        "com.alightcreative.effects.hexshift" to EffectSpec("hexagon_tile_shift", "Hexagon Tile Shift"),
        "com.alightcreative.effects.stretchsegment" to EffectSpec("stretch_segment", "Stretch Segment"),
        "com.alightcreative.effects.rgbsep" to EffectSpec("rgb_split", "RGB Split"),
        "com.alightcreative.effects.magnifybg" to EffectSpec("magnify_background", "Magnify Background"),
        "com.alightcreative.effects.vrplayer" to EffectSpec("viewer_360", "360 Viewer"),
        "com.alightcreative.effects.360-reorient-sphere" to EffectSpec("reorient_sphere_360", "360 Reorient Sphere")
    )

    private val BLEND_MODE_MAP = mapOf(
        "multiply" to "MULTIPLY",
        "screen" to "SCREEN",
        "overlay" to "OVERLAY",
        "soft-light" to "SOFT_LIGHT",
        "hard-light" to "HARD_LIGHT",
        "color-dodge" to "COLOR_DODGE",
        "color-burn" to "COLOR_BURN",
        "lighten" to "LIGHTEN",
        "darken" to "DARKEN",
        "diff" to "DIFFERENCE",
        "exclusion" to "EXCLUSION",
        "hue" to "HUE",
        "saturation" to "SATURATION",
        "color" to "COLOR",
        "luminance" to "LUMINOSITY"
    )

    fun convert(xmlInput: InputStream, kfOutput: OutputStream): ConversionReport {
        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = false
        val parser = factory.newPullParser()
        parser.setInput(xmlInput, "UTF-8")

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            if (eventType == XmlPullParser.START_TAG && parser.name == "scene") {
                val scene = parseScene(parser)
                return writeKeyflowZip(scene, kfOutput)
            }
            eventType = parser.next()
        }
        throw IllegalArgumentException("File XML tidak mengandung tag <scene> Alight Motion yang valid.")
    }

    private fun parseScene(parser: XmlPullParser): SceneData {
        val title = parser.getAttributeValue(null, "title")?.ifBlank { "Converted Project" } ?: "Converted Project"
        val width = parser.getAttributeValue(null, "width")?.toIntOrNull() ?: 1080
        val height = parser.getAttributeValue(null, "height")?.toIntOrNull() ?: 1080
        val bgcolor = parser.getAttributeValue(null, "bgcolor") ?: "#ff000000"
        val totalTime = parser.getAttributeValue(null, "totalTime")?.toLongOrNull() ?: 5000L
        val fps = parser.getAttributeValue(null, "fps")?.toIntOrNull() ?: 30
        val modified = parser.getAttributeValue(null, "modifiedTime")?.toLongOrNull()
            ?: System.currentTimeMillis()

        val layers = mutableListOf<AmLayer>()
        var eventType = parser.next()
        while (!(eventType == XmlPullParser.END_TAG && parser.name == "scene")) {
            if (eventType == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "shape" -> layers.add(parseShape(parser))
                    "text" -> layers.add(parseText(parser))
                    "embedScene" -> layers.add(parseEmbedScene(parser))
                    "audio" -> layers.add(parseAudio(parser))
                    else -> skipTag(parser)
                }
            }
            eventType = parser.next()
        }
        return SceneData(title, width, height, bgcolor, totalTime, fps, modified, layers)
    }

    private fun parseShape(parser: XmlPullParser): AmLayer.Shape {
        val id = parser.getAttributeValue(null, "id") ?: UUID.randomUUID().toString()
        val label = parser.getAttributeValue(null, "label") ?: "Shape"
        val start = parser.getAttributeValue(null, "startTime")?.toLongOrNull() ?: 0L
        val end = parser.getAttributeValue(null, "endTime")?.toLongOrNull() ?: 5000L
        val hidden = parser.getAttributeValue(null, "hidden") == "true"
        val blending = parser.getAttributeValue(null, "blending")
        val shapeKind = parser.getAttributeValue(null, "s") ?: ".rect"
        val fillType = parser.getAttributeValue(null, "fillType") ?: "color"

        var locStatic: String? = null
        val locKfs = mutableListOf<Keyframe>()
        var scaleStatic: String? = null
        val scaleKfs = mutableListOf<Keyframe>()
        var rotStatic: String? = null
        val rotKfs = mutableListOf<Keyframe>()
        var fillHex: String? = null
        val fillKfs = mutableListOf<Keyframe>()
        val effects = mutableListOf<EffectData>()
        var sizeVec = 100.0 to 100.0
        var strokeWidth = 0.0

        var eventType = parser.next()
        while (!(eventType == XmlPullParser.END_TAG && parser.name == "shape")) {
            if (eventType == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "transform" -> parseTransform(parser, { locStatic = it }, locKfs, { scaleStatic = it }, scaleKfs, { rotStatic = it }, rotKfs)
                    "fillColor" -> {
                        val v = parser.getAttributeValue(null, "value")
                        if (v != null) fillHex = v
                        fillKfs.addAll(parseKeyframes(parser, "fillColor"))
                    }
                    "effect" -> effects.add(parseEffect(parser))
                    "property" -> {
                        if (parser.getAttributeValue(null, "name") == "size") {
                            val parts = parser.getAttributeValue(null, "value")?.split(",")
                            if (parts != null && parts.size >= 2) {
                                sizeVec = (parts[0].toDoubleOrNull() ?: 100.0) to (parts[1].toDoubleOrNull() ?: 100.0)
                            }
                        }
                        skipTag(parser)
                    }
                    "border" -> {
                        strokeWidth = parseBorderSize(parser)
                    }
                    else -> skipTag(parser)
                }
            }
            eventType = parser.next()
        }

        return AmLayer.Shape(
            id = "shape_$id",
            label = label,
            startTimeMs = start,
            endTimeMs = end,
            hidden = hidden,
            blending = blending,
            locationStatic = locStatic,
            locationKfs = locKfs,
            scaleStatic = scaleStatic,
            scaleKfs = scaleKfs,
            rotationStatic = rotStatic,
            rotationKfs = rotKfs,
            effects = effects,
            shapeKind = shapeKind,
            fillType = fillType,
            fillColorHex = fillHex,
            fillColorKfs = fillKfs,
            sizeVec = sizeVec,
            strokeWidth = strokeWidth,
            strokeColorHex = null
        )
    }

    private fun parseText(parser: XmlPullParser): AmLayer.Text {
        val id = parser.getAttributeValue(null, "id") ?: UUID.randomUUID().toString()
        val label = parser.getAttributeValue(null, "label") ?: "Text"
        val start = parser.getAttributeValue(null, "startTime")?.toLongOrNull() ?: 0L
        val end = parser.getAttributeValue(null, "endTime")?.toLongOrNull() ?: 5000L
        val hidden = parser.getAttributeValue(null, "hidden") == "true"
        val blending = parser.getAttributeValue(null, "blending")
        val fontSize = parser.getAttributeValue(null, "size")?.toDoubleOrNull() ?: 24.0
        val align = (parser.getAttributeValue(null, "align") ?: "left").uppercase()
        val wrapWidth = parser.getAttributeValue(null, "wrapWidth")?.toIntOrNull() ?: 512

        var locStatic: String? = null
        val locKfs = mutableListOf<Keyframe>()
        var scaleStatic: String? = null
        val scaleKfs = mutableListOf<Keyframe>()
        var rotStatic: String? = null
        val rotKfs = mutableListOf<Keyframe>()
        var colorHex = "#ffffffff"
        var contentText = "Text"
        val effects = mutableListOf<EffectData>()

        var eventType = parser.next()
        while (!(eventType == XmlPullParser.END_TAG && parser.name == "text")) {
            if (eventType == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "transform" -> parseTransform(parser, { locStatic = it }, locKfs, { scaleStatic = it }, scaleKfs, { rotStatic = it }, rotKfs)
                    "fillColor" -> {
                        parser.getAttributeValue(null, "value")?.let { colorHex = it }
                        skipTag(parser)
                    }
                    "content" -> contentText = parser.nextText()
                    "effect" -> effects.add(parseEffect(parser))
                    else -> skipTag(parser)
                }
            }
            eventType = parser.next()
        }

        return AmLayer.Text(
            id = "text_$id",
            label = label.ifBlank { contentText.take(24) },
            startTimeMs = start,
            endTimeMs = end,
            hidden = hidden,
            blending = blending,
            locationStatic = locStatic,
            locationKfs = locKfs,
            scaleStatic = scaleStatic,
            scaleKfs = scaleKfs,
            rotationStatic = rotStatic,
            rotationKfs = rotKfs,
            effects = effects,
            text = contentText,
            fontSize = fontSize,
            colorHex = colorHex,
            align = align,
            wrapWidth = wrapWidth
        )
    }

    private fun parseEmbedScene(parser: XmlPullParser): AmLayer.EmbedScene {
        val id = parser.getAttributeValue(null, "id") ?: UUID.randomUUID().toString()
        val label = parser.getAttributeValue(null, "label") ?: "Group"
        val start = parser.getAttributeValue(null, "startTime")?.toLongOrNull() ?: 0L
        val end = parser.getAttributeValue(null, "endTime")?.toLongOrNull() ?: 5000L
        val hidden = parser.getAttributeValue(null, "hidden") == "true"
        val blending = parser.getAttributeValue(null, "blending")

        var locStatic: String? = null
        val locKfs = mutableListOf<Keyframe>()
        var scaleStatic: String? = null
        val scaleKfs = mutableListOf<Keyframe>()
        var rotStatic: String? = null
        val rotKfs = mutableListOf<Keyframe>()
        val effects = mutableListOf<EffectData>()
        var childScene: SceneData? = null

        var eventType = parser.next()
        while (!(eventType == XmlPullParser.END_TAG && parser.name == "embedScene")) {
            if (eventType == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "transform" -> parseTransform(parser, { locStatic = it }, locKfs, { scaleStatic = it }, scaleKfs, { rotStatic = it }, rotKfs)
                    "scene" -> childScene = parseScene(parser)
                    "effect" -> effects.add(parseEffect(parser))
                    else -> skipTag(parser)
                }
            }
            eventType = parser.next()
        }

        return AmLayer.EmbedScene(
            id = "group_$id",
            label = label,
            startTimeMs = start,
            endTimeMs = end,
            hidden = hidden,
            blending = blending,
            locationStatic = locStatic,
            locationKfs = locKfs,
            scaleStatic = scaleStatic,
            scaleKfs = scaleKfs,
            rotationStatic = rotStatic,
            rotationKfs = rotKfs,
            effects = effects,
            childScene = childScene
        )
    }

    private fun parseAudio(parser: XmlPullParser): AmLayer.Audio {
        val id = parser.getAttributeValue(null, "id") ?: UUID.randomUUID().toString()
        val label = parser.getAttributeValue(null, "label") ?: "Audio"
        val start = parser.getAttributeValue(null, "startTime")?.toLongOrNull() ?: 0L
        val end = parser.getAttributeValue(null, "endTime")?.toLongOrNull() ?: 5000L
        val src = parser.getAttributeValue(null, "src") ?: ""
        skipTag(parser)
        return AmLayer.Audio("audio_$id", label, start, end, false, src = src)
    }

    private fun parseTransform(
        parser: XmlPullParser,
        onLocStatic: (String) -> Unit,
        locKfs: MutableList<Keyframe>,
        onScaleStatic: (String) -> Unit,
        scaleKfs: MutableList<Keyframe>,
        onRotStatic: (String) -> Unit,
        rotKfs: MutableList<Keyframe>
    ) {
        var eventType = parser.next()
        while (!(eventType == XmlPullParser.END_TAG && parser.name == "transform")) {
            if (eventType == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "location" -> {
                        parser.getAttributeValue(null, "value")?.let(onLocStatic)
                        locKfs.addAll(parseKeyframes(parser, "location"))
                    }
                    "scale" -> {
                        parser.getAttributeValue(null, "value")?.let(onScaleStatic)
                        scaleKfs.addAll(parseKeyframes(parser, "scale"))
                    }
                    "rotation" -> {
                        parser.getAttributeValue(null, "value")?.let(onRotStatic)
                        rotKfs.addAll(parseKeyframes(parser, "rotation"))
                    }
                    else -> skipTag(parser)
                }
            }
            eventType = parser.next()
        }
    }

    private fun parseKeyframes(parser: XmlPullParser, parentTag: String): List<Keyframe> {
        val list = mutableListOf<Keyframe>()
        var eventType = parser.next()
        while (!(eventType == XmlPullParser.END_TAG && parser.name == parentTag)) {
            if (eventType == XmlPullParser.START_TAG && parser.name == "kf") {
                val t = parser.getAttributeValue(null, "t")?.toDoubleOrNull() ?: 0.0
                val v = parser.getAttributeValue(null, "v") ?: ""
                list.add(Keyframe(t, v))
            }
            eventType = parser.next()
        }
        return list.sortedBy { it.tNorm }
    }

    private fun parseEffect(parser: XmlPullParser): EffectData {
        val id = parser.getAttributeValue(null, "id") ?: ""
        val props = mutableMapOf<String, Pair<String, String>>()
        var eventType = parser.next()
        while (!(eventType == XmlPullParser.END_TAG && parser.name == "effect")) {
            if (eventType == XmlPullParser.START_TAG && parser.name == "property") {
                val name = parser.getAttributeValue(null, "name") ?: ""
                val type = parser.getAttributeValue(null, "type") ?: "float"
                val value = parser.getAttributeValue(null, "value") ?: ""
                if (name.isNotEmpty()) props[name] = type to value
                skipTag(parser)
            }
            eventType = parser.next()
        }
        return EffectData(id, props)
    }

    private fun parseBorderSize(parser: XmlPullParser): Double {
        var size = 0.0
        var eventType = parser.next()
        while (!(eventType == XmlPullParser.END_TAG && parser.name == "border")) {
            if (eventType == XmlPullParser.START_TAG && parser.name == "size") {
                size = parser.getAttributeValue(null, "value")?.toDoubleOrNull() ?: 0.0
            }
            eventType = parser.next()
        }
        return size
    }

    private fun skipTag(parser: XmlPullParser) {
        var depth = 1
        while (depth > 0) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
            }
        }
    }

    private fun writeKeyflowZip(scene: SceneData, output: OutputStream): ConversionReport {
        val ratio = computeRatio(scene.width, scene.height)
        val resolution = "${minOf(scene.width, scene.height)}p"

        val manifestJson = JSONObject().apply {
            put("format", 1)
            put("exportedAt", System.currentTimeMillis())
            put("app", "1.7.0")
            put("build", 41)
            put("includesMedia", false)
            put("device", "AM-to-Keyflow Converter (${Build.MANUFACTURER} ${Build.MODEL})")
            put("project", JSONObject().apply {
                put("name", scene.title)
                put("fps", scene.fps)
                put("ratio", ratio)
                put("resolution", resolution)
                put("createdAt", scene.modifiedTimeMs)
            })
            put("assets", JSONObject())
        }

        val layersArray = JSONArray()
        val transformX = JSONObject()
        val transformY = JSONObject()
        val scaleObj = JSONObject()
        val scaleYObj = JSONObject()
        val rotateObj = JSONObject()
        val anchorX = JSONObject()
        val anchorY = JSONObject()
        val opacity = JSONObject()
        val visibility = JSONObject()
        val blendMode = JSONObject()
        val blendOpacity = JSONObject()
        val blendStrength = JSONObject()
        val kfPosX = JSONObject()
        val kfPosY = JSONObject()
        val kfScale = JSONObject()
        val kfScaleY = JSONObject()
        val kfRotate = JSONObject()
        val fxObj = JSONObject()

        var mappedEffectsCount = 0
        val unmappedEffects = linkedSetOf<String>()
        val warnings = mutableListOf<String>()

        fun processLayer(layer: AmLayer) {
            if (layer is AmLayer.Audio) {
                warnings.add("Audio '${layer.label}' (${layer.src}) dilewati karena Keyflow membutuhkan file media lokal di dalam ZIP.")
                return
            }

            if (layer is AmLayer.EmbedScene) {
                val childIds = JSONArray()
                layer.childScene?.layers?.forEach { child ->
                    if (child !is AmLayer.Audio) {
                        childIds.put(child.id)
                        processLayer(child)
                    }
                }
                layersArray.put(JSONObject().apply {
                    put("id", layer.id)
                    put("name", layer.label)
                    put("type", "GROUP")
                    put("isLocked", false)
                    put("inPointMs", layer.startTimeMs)
                    put("outPointMs", layer.endTimeMs)
                    put("content", JSONObject().apply {
                        put("kind", "GROUP")
                        put("childIds", childIds)
                        put("collapse", true)
                        put("cameraPassThrough", true)
                    })
                })
            } else if (layer is AmLayer.Shape) {
                val fillInt = when (layer.fillType) {
                    "none" -> 0L
                    else -> parseArgbHex(layer.fillColorHex ?: layer.fillColorKfs.firstOrNull()?.value ?: "#ffffffff")
                }
                layersArray.put(JSONObject().apply {
                    put("id", layer.id)
                    put("name", layer.label)
                    put("type", "SHAPE")
                    put("isLocked", false)
                    put("inPointMs", layer.startTimeMs)
                    put("outPointMs", layer.endTimeMs)
                    put("content", JSONObject().apply {
                        put("kind", "SHAPE")
                        put("shapeType", "RECTANGLE")
                        put("fillColor", fillInt)
                        put("strokeColor", if (layer.strokeWidth > 0) 4294967295L else 0L)
                        put("strokeWidth", layer.strokeWidth)
                        put("width", layer.sizeVec.first)
                        put("height", layer.sizeVec.second)
                        put("cornerRadius", 0)
                    })
                })
            } else if (layer is AmLayer.Text) {
                layersArray.put(JSONObject().apply {
                    put("id", layer.id)
                    put("name", layer.label)
                    put("type", "TEXT")
                    put("isLocked", false)
                    put("inPointMs", layer.startTimeMs)
                    put("outPointMs", layer.endTimeMs)
                    put("content", JSONObject().apply {
                        put("kind", "TEXT")
                        put("text", layer.text)
                        put("fontSize", layer.fontSize)
                        put("color", parseArgbHex(layer.colorHex))
                        put("strokeColor", 0L)
                        put("strokeWidth", 0)
                        put("fontWeight", 400)
                        put("textAlign", layer.align)
                        put("fontStyle", "NORMAL")
                        put("width", layer.wrapWidth)
                        put("height", (layer.fontSize * 2.5).toInt())
                        put("lineHeight", 1.2)
                        put("letterSpacing", 0)
                        put("textAnimators", JSONArray())
                    })
                })
            }

            // Transform mapping: AM top-left origin -> Keyflow center origin
            val halfW = scene.width / 2.0
            val halfH = scene.height / 2.0
            val durationMs = (layer.endTimeMs - layer.startTimeMs).coerceAtLeast(1L)

            val initLoc = parseVec2(layer.locationStatic ?: layer.locationKfs.firstOrNull()?.value, halfW, halfH)
            transformX.put(layer.id, formatNum(initLoc.first - halfW))
            transformY.put(layer.id, formatNum(initLoc.second - halfH))

            if (layer.locationKfs.isNotEmpty()) {
                val kx = JSONArray()
                val ky = JSONArray()
                for (kf in layer.locationKfs) {
                    val tMs = (kf.tNorm * durationMs).roundToLong()
                    val v = parseVec2(kf.value, halfW, halfH)
                    kx.put(kfObj(tMs, v.first - halfW))
                    ky.put(kfObj(tMs, v.second - halfH))
                }
                kfPosX.put(layer.id, kx)
                kfPosY.put(layer.id, ky)
            }

            // Scale mapping: AM multiplier (1.0) -> Keyflow percentage (100)
            val initScale = parseVec2(layer.scaleStatic ?: layer.scaleKfs.firstOrNull()?.value, 1.0, 1.0)
            scaleObj.put(layer.id, formatNum(initScale.first * 100.0))
            scaleYObj.put(layer.id, formatNum(initScale.second * 100.0))

            if (layer.scaleKfs.isNotEmpty()) {
                val ks = JSONArray()
                val ksy = JSONArray()
                for (kf in layer.scaleKfs) {
                    val tMs = (kf.tNorm * durationMs).roundToLong()
                    val v = parseVec2(kf.value, 1.0, 1.0)
                    ks.put(kfObj(tMs, v.first * 100.0))
                    ksy.put(kfObj(tMs, v.second * 100.0))
                }
                kfScale.put(layer.id, ks)
                kfScaleY.put(layer.id, ksy)
            }

            // Rotation mapping
            val initRot = (layer.rotationStatic ?: layer.rotationKfs.firstOrNull()?.value)?.toDoubleOrNull() ?: 0.0
            rotateObj.put(layer.id, formatNum(initRot))
            if (layer.rotationKfs.isNotEmpty()) {
                val kr = JSONArray()
                for (kf in layer.rotationKfs) {
                    val tMs = (kf.tNorm * durationMs).roundToLong()
                    val v = kf.value.toDoubleOrNull() ?: 0.0
                    kr.put(kfObj(tMs, v))
                }
                kfRotate.put(layer.id, kr)
            }

            anchorX.put(layer.id, "0.5")
            anchorY.put(layer.id, "0.5")
            opacity.put(layer.id, "1.0")
            visibility.put(layer.id, (!layer.hidden).toString())
            blendMode.put(layer.id, BLEND_MODE_MAP[layer.blending] ?: "NORMAL")
            blendOpacity.put(layer.id, "1.0")
            blendStrength.put(layer.id, "1.0")

            // Effects mapping
            if (layer.effects.isNotEmpty()) {
                val fxList = JSONArray()
                for (eff in layer.effects) {
                    val spec = EFFECT_MAP[eff.id]
                    if (spec != null) {
                        mappedEffectsCount++
                        fxList.put(JSONObject().apply {
                            put("instanceId", UUID.randomUUID().toString())
                            put("specId", spec.specId)
                            put("name", spec.displayName)
                            put("enabled", true)
                            put("values", JSONObject())
                        })
                    } else {
                        unmappedEffects.add(eff.id)
                    }
                }
                if (fxList.length() > 0) {
                    fxObj.put(layer.id, fxList)
                }
            }
        }

        scene.layers.forEach(::processLayer)

        val projectJson = JSONObject().apply {
            put("layers", layersArray)
            put("transformX", transformX)
            put("transformY", transformY)
            put("scale", scaleObj)
            put("transformZ", JSONObject())
            put("rotateX", JSONObject())
            put("rotateY", JSONObject())
            put("scaleY", scaleYObj)
            put("rotate", rotateObj)
            put("anchorX", anchorX)
            put("anchorY", anchorY)
            put("opacity", opacity)
            put("visibility", visibility)
            put("blendMode", blendMode)
            put("blendOpacity", blendOpacity)
            put("blendStrength", blendStrength)
            put("maskMode", JSONObject())
            put("motionBlur", JSONObject())
            put("shutterAngle", 180)
            put("backgroundColor", parseArgbHex(scene.bgcolorHex))
            put("textPxPerUnit", 2.75)
            put("markers", JSONArray())
            put("volume", JSONObject())
            put("gridVisible", false)
            put("previewQuality", "Full")
            put("groupSpanGates", true)
            put("kfPosX", kfPosX)
            put("kfPosY", kfPosY)
            put("kfPosZ", JSONObject())
            put("kfScale", kfScale)
            put("kfScaleY", kfScaleY)
            put("kfRotate", kfRotate)
            put("kfRotateX", JSONObject())
            put("kfRotateY", JSONObject())
            put("kfOpacity", JSONObject())
            put("kfAnchorX", JSONObject())
            put("kfAnchorY", JSONObject())
            put("kfStrength", JSONObject())
            put("fx", fxObj)
        }

        val thumbBytes = renderThumbnailJpeg(scene)

        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifestJson.toString().toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("project.json"))
            zip.write(projectJson.toString().toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("thumbnail.jpg"))
            zip.write(thumbBytes)
            zip.closeEntry()
        }

        return ConversionReport(
            projectName = scene.title,
            width = scene.width,
            height = scene.height,
            fps = scene.fps,
            totalTimeMs = scene.totalTimeMs,
            layerCount = layersArray.length(),
            mappedEffectsCount = mappedEffectsCount,
            unmappedEffects = unmappedEffects.toList(),
            warnings = warnings
        )
    }

    private fun renderThumbnailJpeg(scene: SceneData): ByteArray {
        val bmp = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bg = try {
            Color.parseColor(scene.bgcolorHex)
        } catch (_: Exception) {
            Color.BLACK
        }
        canvas.drawColor(bg)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (Color.red(bg) + Color.green(bg) + Color.blue(bg) > 380) Color.BLACK else Color.WHITE
            textSize = 22f
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText(scene.title.take(16), 128f, 128f, paint)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private fun kfObj(tMs: Long, v: Double): JSONObject = JSONObject().apply {
        put("t", tMs)
        put("v", v)
        put("i", "BEZIER")
    }

    private fun parseVec2(raw: String?, defX: Double, defY: Double): Pair<Double, Double> {
        if (raw.isNullOrBlank()) return defX to defY
        val parts = raw.split(",")
        val x = parts.getOrNull(0)?.trim()?.toDoubleOrNull() ?: defX
        val y = parts.getOrNull(1)?.trim()?.toDoubleOrNull() ?: defY
        return x to y
    }

    private fun parseArgbHex(hex: String): Long {
        val clean = hex.removePrefix("#")
        return when (clean.length) {
            8 -> clean.toLongOrNull(16) ?: 4294967295L
            6 -> ("ff$clean").toLongOrNull(16) ?: 4294967295L
            else -> 4294967295L
        }
    }

    private fun computeRatio(w: Int, h: Int): String {
        if (w <= 0 || h <= 0) return "1:1"
        fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
        val g = gcd(w, h)
        return "${w / g}:${h / g}"
    }

    private fun formatNum(v: Double): String {
        return if (v % 1.0 == 0.0) v.toLong().toString() else String.format(java.util.Locale.US, "%.3f", v)
    }
}
