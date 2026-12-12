# VireoLumaTV identity

VireoLumaTV is the application and project name. The approved artwork combines the ring-and-V emblem, the VireoLumaTV Browser wordmark and the android tv pill.

`approved-source.png` is the unchanged owner-supplied reference (1024 × 441 px; SHA-256 `7f7a4166828ad1d1c32cc252e2424817dd87b5be14831167cdb185d04c804772`). It remains outside the APK. Do not trace its contours or replace its gradients with flat fills.

Run `python scripts/generate-brand-assets.py` with a JDK (21+) to export PNG resources. `--check` checks the source hash, dimensions, exported pixels and resource declarations. The JDK image APIs provide proportional bicubic resampling and lossless PNG encoding; there is no additional app dependency.

- Legacy launcher: 80 × 80 dp; emblem height 64 dp.
- Adaptive launcher: 108 × 108 dp layer; emblem fits inside the centered 66 dp safe circle.
- Legacy TV banner: 160 × 90 dp; complete lockup with exterior black padding removed only at the canvas edges.
- Adaptive banner: 240 × 135 dp layer; the same lockup centered in its 160 × 90 dp viewport.
- About: complete mark centered by trimming black margins, 960 × 413 px for a maximum width of 240 dp.
- In-app favicon: 26 dp isolated emblem with the black matte removed, preserving its appearance on black.

PNG resources are tagged xxxhdpi; Android selects and scales them for lower densities. The largest exported image is 960 × 413 px; adaptive layers reuse the images through proportional insets. The launcher supplies its own mask. The superseded traced SVG and XML contours are removed.

The native UI uses TV Material 3 color roles: cyan `#80DEEA` primary on black, `#00363A` on primary, `#004F55` primary container and `#B2EBF2` on container. These are UI colors; they do not recolor the artwork. Existing neutral surfaces, white focus outline and semantic shield colors are retained.

Official guidance consulted 2026-12-11:
- https://developer.android.com/design/ui/tv/guides/system/tv-app-icon-guidelines
- https://developer.android.com/design/ui/tv/guides/styles/color-system
- https://developer.android.com/design/ui/tv/guides/styles/focus-system

Resource exports were inspected locally. Android rendering, minified builds and startup require CI on the exact commit; physical TV acceptance remains separate.
