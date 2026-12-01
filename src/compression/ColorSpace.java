package compression;

import common.DoubleOps;
import common.Matrix;
import common.MatrixView;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.util.List;
import java.util.Locale;

// Rozkład bitmapy na 3 macierze (kanały) o wartościach 0..255 i złożenie z powrotem.
public enum ColorSpace {
    // H to kąt: 0 i 255 to ten sam czerwony, więc przy czerwieniach w H są skoki 0 <-> 255,
    // a skoki psują niski rząd bloków. V to jasność, S nasycenie.
    HSV("H", "S", "V"),
    // polecenie: 3 macierze Red Green Blue
    RGB("R", "G", "B");

    public final List<String> channels;  // nazwy kanałów, w kolejności macierzy z split

    ColorSpace(String... channels) {
        this.channels = List.of(channels);
    }

    public static ColorSpace parse(String s) {
        return valueOf(s.trim().toUpperCase(Locale.ROOT));
    }

    public List<Matrix<double[]>> split(DoubleOps ops, BufferedImage img) {
        int h = img.getHeight(), w = img.getWidth();
        var out = List.of(ops.newMatrix(h, w), ops.newMatrix(h, w), ops.newMatrix(h, w));
        var v = out.stream().map(Matrix::view).toList();
        float[] f = new float[3];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int p = img.getRGB(x, y), r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                if (this == HSV) {
                    Color.RGBtoHSB(r, g, b, f);
                    for (int c = 0; c < 3; c++) ops.set(v.get(c), y, x, Math.round(f[c] * 255));
                } else {
                    ops.set(v.get(0), y, x, r);
                    ops.set(v.get(1), y, x, g);
                    ops.set(v.get(2), y, x, b);
                }
            }
        return out;
    }

    // wartości po dekompresji wychodzą poza 0..255: H zawijamy modulo (to kąt), resztę obcinamy
    public BufferedImage join(DoubleOps ops, List<Matrix<double[]>> ch) {
        int h = ch.getFirst().rows(), w = ch.getFirst().cols();
        MatrixView<double[]> v0 = ch.get(0).view(), v1 = ch.get(1).view(), v2 = ch.get(2).view();
        var img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                double a = ops.get(v0, y, x), b = ops.get(v1, y, x), c = ops.get(v2, y, x);
                if (this == HSV) {
                    double hue = ((a % 255) + 255) % 255;
                    img.setRGB(x, y, Color.HSBtoRGB((float) (hue / 255), (float) (clamp(b) / 255), (float) (clamp(c) / 255)));
                } else {
                    img.setRGB(x, y, (byte8(a) << 16) | (byte8(b) << 8) | byte8(c));
                }
            }
        return img;
    }

    static double clamp(double x) {
        return Math.clamp(x, 0, 255);
    }

    private static int byte8(double x) {
        return (int) Math.round(clamp(x));
    }
}
