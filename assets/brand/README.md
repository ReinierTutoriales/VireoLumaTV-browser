# VireoLumaTV identity

**VireoLumaTV is the official application and project name. VLTV is only its initials, used in the logo; it is not a separate brand or a replacement name.** Use VireoLumaTV in application labels, project descriptions and release titles. Keep VLTV unchanged when referring to the lettering in the logo.

The approved identity uses the cyan ring-and-V emblem (`#00F8FC`), white `VireoLumaTV Browser` wordmark (`#FFFFFF`), and teal `android tv` pill (`#00696F`) on deep black (`#050708`).

- `approved-source.png`: unchanged approved reference, retained outside the APK.
- `logo.svg`: production master with flat sRGB paths (`emblem`, `pill`, `letters`) and no embedded font or bitmap, for scalable rendering.
- `logo-readme-light.svg` / `logo-readme-dark.svg`: transparent, tightly framed variants for the public README (deep teal `#00838F` + `#B2EBF2` + `#0D131F` for light backgrounds; cyan `#00F8FC` + `#00696F` + `#FFFFFF` for dark backgrounds).
- `python scripts/generate-brand-assets.py`: regenerate Android resources and README variants; `--check` detects drift and runs in CI.

Android 7 receives scalable legacy launcher resources (80 × 80 dp icon with 8 dp safe margins and 160 × 90 dp banner with 12 × 9 dp safe margins). Android 8+ receives adaptive foreground/background layers: the 108 × 108 dp launcher emblem remains inside the 66 dp circular safe region (64 × 64 dp, well within the 72 × 72 dp safe zone), and the 240 × 135 dp TV banner foreground centers the full lockup inside the 160 × 90 dp safe area (`136 × 72` dp). Android applies its own mask: no black corner pixels, pre-applied shadows or duplicate outlines are baked into the resources.

The public README leads with the transparent logo, product benefits and download link; installation details stay expandable and the explanation of VLTV stays in the footer.

The small in-app favicon (`brand_symbol.xml`, 24 × 24 dp) and About/legacy launcher icon (`brand_logo.xml`, 80 × 80 dp) use the ring-and-V emblem; the TV banner uses the complete lockup. The app accent follows `@color/brand_foreground`. Black AMOLED surfaces and semantic shield/error colors retain their existing behavior.

Guidance consulted on 2026-11-11:
- https://developer.android.com/design/ui/tv/guides/system/tv-app-icon-guidelines
- https://developer.android.com/develop/ui/compose/system/icon_design_adaptive

The vector resources and generator ship with the source; the reference image does not ship in the application. No additional runtime library is used.
