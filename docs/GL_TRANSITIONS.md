# GL Transitions

CAPCAKE adds these eight GL transitions from the MIT-licensed gl-transitions collection:

- OutlineTear — ragged paper tear along the outgoing image.
- PaperLayers — incoming image assembled from brightness-based paper sheets.
- WhipPan — directional whip pan with motion blur.
- ColorDistance — pixels switch according to source-color distance.
- Doorway — outgoing image opens like double doors.
- ZoomInOut — zooms the outgoing and incoming images around the midpoint.
- SimpleZoom — zooms into the outgoing image before fading to the incoming image.
- Stratify — separates the outgoing image into light and dark layers.

The upstream GLSL sources, including author and license headers, are stored in
`app/src/main/assets/transitions/<Name>.glsl`. CAPCAKE uses packed-frame
Media3 shader adapters for export and a two-source GLES preview renderer.
Both render paths preserve the source-frame endpoints at progress 0 and 1.

Upstream project: https://github.com/gl-transitions/gl-transitions
