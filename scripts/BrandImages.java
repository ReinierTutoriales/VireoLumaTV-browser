import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import javax.imageio.ImageIO;

/** Build-time exports from the approved pixels; no tracing, palette reduction or runtime library. */
class BrandImages {
    static Path root;
    static boolean check;

    public static void main(String[] args) throws Exception {
        root = Path.of(args[0]);
        check = args.length > 1 && args[1].equals("--check");
        byte[] bytes = Files.readAllBytes(root.resolve("assets/brand/approved-source.png"));
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        if (!hash.equals("7f7a4166828ad1d1c32cc252e2424817dd87b5be14831167cdb185d04c804772"))
            throw new IllegalStateException("Review the approved artwork and emblem bounds before regenerating.");
        BufferedImage source = ImageIO.read(new java.io.ByteArrayInputStream(bytes));
        if (source.getWidth() != 1024 || source.getHeight() != 441)
            throw new IllegalStateException("Unexpected artwork dimensions");
        // This region contains the complete ring and V, before the first wordmark letter at x=340.
        BufferedImage emblem = source.getSubimage(82, 81, 256, 280);
        BufferedImage transparent = new BufferedImage(256, 280, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 280; y++) for (int x = 0; x < 256; x++) {
            int rgb = emblem.getRGB(x, y);
            int r = rgb >> 16 & 255, g = rgb >> 8 & 255, b = rgb & 255;
            int a = Math.max(r, Math.max(g, b));
            // Remove the black matte; compositing on black retains the original channel values.
            transparent.setRGB(x, y, a == 0 ? 0 : (a << 24)
                | ((r * 255 + a / 2) / a << 16)
                | ((g * 255 + a / 2) / a << 8) | (b * 255 + a / 2) / a);
        }
        emit("drawable-xxxhdpi/brand_logo.png", fit(transparent, 320, 320, 256, true));
        emit("drawable-xxxhdpi/brand_symbol.png", fit(transparent, 104, 104, 96, false));
        // Visible bounds of the approved mark: [86, 914) x [87, 388). Center the ink,
        // trimming only black margins. At 240 dp the About header needs 960 px at xxxhdpi.
        BufferedImage lockup = source.getSubimage(20, 28, 960, 413);
        emit("drawable-xxxhdpi/brand_banner_pixels.png", fit(lockup, 640, 360, 413.0 * 672 / 1024, true));
        emit("drawable-xxxhdpi/brand_lockup.png", fit(lockup, 960, 413, 413, true));
        System.out.println(check ? "Artwork pixels and proportions match the approved PNG." : "Lossless PNG resources generated.");
    }

    static BufferedImage fit(BufferedImage input, int width, int height, double contentHeight, boolean black) {
        BufferedImage output = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = output.createGraphics();
        try {
            if (black) { graphics.setColor(Color.BLACK); graphics.fillRect(0, 0, width, height); }
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.setRenderingHint(RenderingHints.KEY_ALPHA_INTERPOLATION, RenderingHints.VALUE_ALPHA_INTERPOLATION_QUALITY);
            double scale = contentHeight / input.getHeight();
            AffineTransform transform = AffineTransform.getTranslateInstance(
                (width - input.getWidth() * scale) / 2, (height - contentHeight) / 2);
            transform.scale(scale, scale);
            graphics.drawImage(input, transform, null);
        } finally { graphics.dispose(); }
        return output;
    }

    static void emit(String name, BufferedImage image) throws Exception {
        Path path = root.resolve("app/src/main/res/" + name);
        if (check) {
            if (!Files.isRegularFile(path)) throw new IllegalStateException("Missing " + name);
            BufferedImage actual = ImageIO.read(path.toFile());
            int w = image.getWidth(), h = image.getHeight();
            if (actual.getWidth() != w || actual.getHeight() != h
                || !Arrays.equals(actual.getRGB(0, 0, w, h, null, 0, w), image.getRGB(0, 0, w, h, null, 0, w)))
                throw new IllegalStateException("Regenerate " + name);
        } else {
            Files.createDirectories(path.getParent());
            ImageIO.write(image, "png", path.toFile());
        }
    }
}
