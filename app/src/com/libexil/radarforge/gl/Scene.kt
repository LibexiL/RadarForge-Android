package com.libexil.radarforge.gl

import com.libexil.radarforge.core.ColorTable
import com.libexil.radarforge.core.Field
import com.libexil.radarforge.core.ProjectedLayer
import com.libexil.radarforge.core.Raster

class LayerDraw(
    val layer: ProjectedLayer,
    val color: Int,
    val widthPx: Float,
    val maxViewKm: Float = Float.MAX_VALUE,     // hidden when the view is wider than this
    val halo: Boolean = false,
    val innerPx: Float = 0f,
)

class PanelDraw(
    val field: Field?, val table: ColorTable, val smooth: Boolean,
    val rasters: List<Raster> = emptyList(), val lines: List<LayerDraw> = emptyList(),
)

class Scene(
    val mapBg: Int,
    val gapBg: Int,
    val layers: List<LayerDraw>,
    val overlays: List<LayerDraw>,              // drawn last (warnings)
    val panels: List<PanelDraw>,
    val keep: List<Field>,
) {
    companion object {
        val EMPTY = Scene(0xff08080c.toInt(), 0xff1f1f24.toInt(), emptyList(), emptyList(), emptyList(), emptyList())
    }
}
