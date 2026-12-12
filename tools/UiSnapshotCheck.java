import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.imageio.ImageIO;

/** Compare deterministic Compose fixtures from the same device profile. Run with Java 17. */
public final class UiSnapshotCheck {
    private static final int CHANNEL_TOLERANCE = 8;
    private static final double MAX_CHANGED_FRACTION = 0.001;
    private static final List<String> CASES = List.of("light", "dark", "large", "rtl");

    private static boolean changed(int a, int b) {
        for (int shift = 0; shift <= 24; shift += 8) {
            if (Math.abs(((a >>> shift) & 255) - ((b >>> shift) & 255)) > CHANNEL_TOLERANCE) return true;
        }
        return false;
    }

    private static BufferedImage read(Path path) throws IOException {
        BufferedImage image = ImageIO.read(path.toFile());
        if (image == null) throw new IOException("Invalid PNG " + path);
        return image;
    }

    private static boolean check(String name, Path baseline, Path current, Path diff) throws IOException {
        String file = "reference-" + name + ".png";
        BufferedImage expected = read(baseline.resolve(file));
        BufferedImage actual = read(current.resolve(file));
        int w = expected.getWidth(), h = expected.getHeight();
        if (actual.getWidth() != w || actual.getHeight() != h) {
            System.out.printf("%s\t%dx%d\t%dx%d\t-\t-\tSIZE_MISMATCH%n",
                name, w, h, actual.getWidth(), actual.getHeight());
            return false;
        }
        BufferedImage mask = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        int count = 0;
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int a = expected.getRGB(x, y);
            boolean delta = changed(a, actual.getRGB(x, y));
            if (delta) count++;
            mask.setRGB(x, y, delta ? 0xff155d : ((a & 0xfefefe) >>> 1));
        }
        double fraction = count / ((double) w * h);
        boolean pass = fraction <= MAX_CHANGED_FRACTION;
        System.out.printf(java.util.Locale.ROOT, "%s\t%dx%d\t%dx%d\t%d\t%.8f\t%s%n",
            name, w, h, w, h, count, fraction, pass ? "PASS" : "FAIL");
        Path output = diff.resolve("diff-" + name + ".png");
        if (count > 0) ImageIO.write(mask, "png", output.toFile());
        else Files.deleteIfExists(output);
        return pass;
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 3) throw new IllegalArgumentException("Usage: java tools/UiSnapshotCheck.java baseline current diff");
        Path baseline = Path.of(args[0]), current = Path.of(args[1]), diff = Files.createDirectories(Path.of(args[2]));
        if (Files.isSameFile(baseline, current)) throw new IllegalArgumentException("Choose two different runs");
        boolean pass = true;
        System.out.println("case\tbaselinePx\tcurrentPx\tchangedPixels\tfraction\tresult");
        for (String name : CASES) pass &= check(name, baseline, current, diff);
        if (!pass) System.exit(1);
    }
}
