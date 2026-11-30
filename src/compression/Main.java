package compression;

import common.DoubleOps;
import common.Matrix;
import common.MatrixView;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Image;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.Random;
import java.util.stream.IntStream;

public class Main {
    private static final int N = 512;    // bok bitmapy, potęga 2 (sigma_{2^k} z polecenia)
    private static final int SCALE = 2;  // powiększenie rysunków drzew
    private static final String[] CHANNELS = {"H", "S", "V"};
    private static final Path OUT = Path.of("test_data", "compression");

    public static void main(String[] args) throws IOException {
        Locale.setDefault(Locale.ROOT);
        switch (args.length < 1 ? "0" : args[0]) {
            case "0" -> testAll();
            case "1" -> report(Path.of(args[1]));
            case "2" -> custom(Path.of(args[1]), Integer.parseInt(args[2]), new double[]{
                    Double.parseDouble(args[3]), Double.parseDouble(args[4]), Double.parseDouble(args[5])});
            default -> throw new IllegalArgumentException("Nieznany tryb: " + args[0]);
        }
    }

    // wszystkie rysunki do sprawozdania: oryginał, kanały, widmo, 6 konfiguracji z polecenia
    // (każda w wersji z wykładu i z oszczędzaniem pamięci)
    private static void report(Path image) throws IOException {
        var ops = new DoubleOps();
        var hsv = toHsv(ops, load(image));
        Files.createDirectories(OUT);
        Files.deleteIfExists(OUT.resolve("summary.csv"));
        save(fromHsv(ops, hsv), OUT.resolve("original.png"));
        for (int c = 0; c < 3; c++) save(gray(ops, hsv[c]), OUT.resolve(CHANNELS[c] + ".png"));

        // pełne SVD każdego kanału: widmo do wykresu i progi delta
        long t = System.nanoTime();
        var sigma = new double[3][N];
        IntStream.range(0, 3).parallel().forEach(c -> {
            var u = ops.newMatrix(N, N);
            var s = ops.newMatrix(1, N);
            var v = ops.newMatrix(N, N);
            ops.svd(hsv[c].view(), u.view(), s.view(), v.view());
            for (int k = 0; k < N; k++) sigma[c][k] = ops.get(s.view(), 0, k);
        });
        System.out.printf("SVD całych kanałów: %d ms%n", ms(t));
        var csv = new StringBuilder("k,H,S,V\n");
        for (int k = 0; k < N; k++)
            csv.append(String.format("%d,%.6e,%.6e,%.6e\n", k + 1, sigma[0][k], sigma[1][k], sigma[2][k]));
        Files.writeString(OUT.resolve("singular_values.csv"), csv);

        int[] which = {1, N, N / 2};  // delta = sigma_1, sigma_{2^k}, sigma_{2^k / 2}
        for (boolean saveMemory : new boolean[]{false, true})
            for (int r : new int[]{1, 4})
                for (int k : which) {
                    double[] delta = new double[3];
                    for (int c = 0; c < 3; c++) delta[c] = sigma[c][k - 1];
                    compress(hsv, r, delta, saveMemory, "r" + r + "_s" + k + (saveMemory ? "_mem" : ""));
                }
    }

    // własne parametry: osobne delta dla H, S, V
    private static void custom(Path image, int r, double[] delta) throws IOException {
        var name = String.format("custom_r%d_H%.3g_S%.3g_V%.3g", r, delta[0], delta[1], delta[2]);
        compress(toHsv(new DoubleOps(), load(image)), r, delta, true, name);
    }

    private static void compress(Matrix<double[]>[] hsv, int r, double[] delta, boolean saveMemory, String name) throws IOException {
        var dir = OUT.resolve(name);
        Files.createDirectories(dir);
        // osobne DoubleOps na kanał, żeby liczniki operacji były osobno dla H, S, V
        var ops = new DoubleOps[]{new DoubleOps(), new DoubleOps(), new DoubleOps()};
        long t = System.nanoTime();
        HMatrix[] tree = IntStream.range(0, 3).parallel()
                .mapToObj(c -> HMatrix.create(ops[c], hsv[c].view(), r, delta[c], saveMemory)).toArray(HMatrix[]::new);
        System.out.printf("%s: %d ms%n", name, ms(t));

        @SuppressWarnings("unchecked")
        Matrix<double[]>[] out = new Matrix[3];
        var rows = new StringBuilder();
        for (int c = 0; c < 3; c++) {
            long muls = ops[c].muls.sum(), adds = ops[c].adds.sum();  // przed dekompresją: koszt samej kompresji
            out[c] = tree[c].decompress(ops[c]);
            save(gray(ops[c], out[c]), dir.resolve(CHANNELS[c] + ".png"));
            save(drawTree(tree[c]), dir.resolve("tree_" + CHANNELS[c] + ".png"));
            long numbers = tree[c].numbers();
            rows.append(String.format("%s,%s,%.6e,%d,%d,%.4f,%d,%d\n", name, CHANNELS[c], delta[c],
                    tree[c].leaves(), numbers, numbers / (double) (N * N), muls, adds));
        }
        var rgb = fromHsv(ops[0], out);
        save(rgb, dir.resolve("rgb.png"));
        save(grid(rgb, tree[2]), dir.resolve("grid.png"));

        System.out.print(rows);
        var summary = OUT.resolve("summary.csv");
        if (!Files.exists(summary)) Files.writeString(summary, "config,channel,delta,leaves,numbers,ratio,muls,adds\n");
        Files.writeString(summary, rows, StandardOpenOption.APPEND);
    }

    // środkowy kwadrat obrazu przeskalowany do N x N
    private static BufferedImage load(Path path) throws IOException {
        var src = ImageIO.read(path.toFile());
        if (src == null) throw new IOException("Nieznany format obrazu: " + path);
        int side = Math.min(src.getWidth(), src.getHeight());
        var square = src.getSubimage((src.getWidth() - side) / 2, (src.getHeight() - side) / 2, side, side);
        var img = new BufferedImage(N, N, BufferedImage.TYPE_INT_RGB);
        var g = img.createGraphics();
        g.drawImage(square.getScaledInstance(N, N, Image.SCALE_SMOOTH), 0, 0, null);
        g.dispose();
        return img;
    }

    // RGB -> 3 macierze H, S, V z wartościami całkowitymi 0..255
    @SuppressWarnings("unchecked")
    private static Matrix<double[]>[] toHsv(DoubleOps ops, BufferedImage img) {
        Matrix<double[]>[] hsv = new Matrix[]{ops.newMatrix(N, N), ops.newMatrix(N, N), ops.newMatrix(N, N)};
        float[] f = new float[3];
        for (int y = 0; y < N; y++)
            for (int x = 0; x < N; x++) {
                int p = img.getRGB(x, y);
                Color.RGBtoHSB((p >> 16) & 255, (p >> 8) & 255, p & 255, f);
                for (int c = 0; c < 3; c++) ops.set(hsv[c].view(), y, x, Math.round(f[c] * 255));
            }
        return hsv;
    }

    // H to kąt, więc zawijamy go modulo (255 i 0 to ten sam czerwony); S i V obcinamy do 0..255
    private static BufferedImage fromHsv(DoubleOps ops, Matrix<double[]>[] hsv) {
        var img = new BufferedImage(N, N, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < N; y++)
            for (int x = 0; x < N; x++) {
                double h = ((ops.get(hsv[0].view(), y, x) % 255) + 255) % 255;
                double s = clamp(ops.get(hsv[1].view(), y, x)), v = clamp(ops.get(hsv[2].view(), y, x));
                img.setRGB(x, y, Color.HSBtoRGB((float) (h / 255), (float) (s / 255), (float) (v / 255)));
            }
        return img;
    }

    private static BufferedImage gray(DoubleOps ops, Matrix<double[]> a) {
        var img = new BufferedImage(N, N, BufferedImage.TYPE_BYTE_GRAY);
        var raster = img.getRaster();
        for (int y = 0; y < N; y++)
            for (int x = 0; x < N; x++) raster.setSample(x, y, 0, (int) Math.round(clamp(ops.get(a.view(), y, x))));
        return img;
    }

    private static BufferedImage drawTree(HMatrix tree) {
        var img = new BufferedImage(N * SCALE + 1, N * SCALE + 1, BufferedImage.TYPE_BYTE_GRAY);
        var g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, img.getWidth(), img.getHeight());
        g.setColor(Color.BLACK);
        tree.draw(g, SCALE, true);
        g.dispose();
        return img;
    }

    // ramki liści drzewa narysowane na obrazie: widać, gdzie są szczegóły
    private static BufferedImage grid(BufferedImage rgb, HMatrix tree) {
        var img = new BufferedImage(N * SCALE + 1, N * SCALE + 1, BufferedImage.TYPE_INT_RGB);
        var g = img.createGraphics();
        g.drawImage(rgb, 0, 0, N * SCALE, N * SCALE, null);
        g.setColor(new Color(255, 0, 0, 160));
        tree.draw(g, SCALE, false);
        g.dispose();
        return img;
    }

    private static void save(BufferedImage img, Path path) throws IOException {
        ImageIO.write(img, "png", path.toFile());
    }

    private static double clamp(double x) {
        return Math.max(0, Math.min(255, x));
    }

    private static long ms(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    // max |x - y| po elementach
    private static double maxDiff(DoubleOps ops, MatrixView<double[]> x, MatrixView<double[]> y) {
        double err = 0;
        for (int i = 0; i < x.rows(); i++)
            for (int j = 0; j < x.cols(); j++) err = Math.max(err, Math.abs(ops.get(x, i, j) - ops.get(y, i, j)));
        return err;
    }

    // sprawdzenie SVD (U S V^T = A, ortonormalność, kolejność) i drzewa
    private static void testAll() {
        var ops = new DoubleOps();
        var rnd = new Random(42);
        // ostatni przypadek to blok wewnątrz większej macierzy: widok z innym krokiem wiersza niż jego szerokość
        var big = ops.random(80, 90, 0, 255, rnd);
        var cases = new java.util.ArrayList<MatrixView<double[]>>();
        for (int[] dim : new int[][]{{7, 5}, {5, 7}, {64, 64}, {1, 6}, {6, 1}})
            cases.add(ops.random(dim[0], dim[1], 0, 255, rnd).view());
        cases.add(big.view().block(10, 20, 33, 41));

        for (var a : cases) {
            int m = a.rows(), n = a.cols(), k = Math.min(m, n);
            var u = ops.newMatrix(m, k);
            var s = ops.newMatrix(1, k);
            var v = ops.newMatrix(n, k);
            ops.svd(a, u.view(), s.view(), v.view());

            // U * diag(s) * V^T
            var us = ops.newMatrix(m, k);
            var vt = ops.newMatrix(k, n);
            for (int i = 0; i < m; i++)
                for (int l = 0; l < k; l++) ops.set(us.view(), i, l, ops.get(u.view(), i, l) * ops.get(s.view(), 0, l));
            for (int l = 0; l < k; l++)
                for (int j = 0; j < n; j++) ops.set(vt.view(), l, j, ops.get(v.view(), j, l));
            var prod = ops.newMatrix(m, n);
            ops.multiply(us.view(), vt.view(), prod.view());
            double err = maxDiff(ops, prod.view(), a);

            // U^T U = I oraz V^T V = I
            for (int p = 0; p < k; p++) {
                if (p > 0 && ops.get(s.view(), 0, p) > ops.get(s.view(), 0, p - 1))
                    throw new AssertionError("nieposortowane s");
                for (int q = 0; q < k; q++) {
                    double uu = 0, vv = 0, id = p == q ? 1 : 0;
                    for (int i = 0; i < m; i++) uu += ops.get(u.view(), i, p) * ops.get(u.view(), i, q);
                    for (int j = 0; j < n; j++) vv += ops.get(v.view(), j, p) * ops.get(v.view(), j, q);
                    err = Math.max(err, Math.max(Math.abs(uu - id), Math.abs(vv - id)));
                }
            }
            System.out.printf("SVD %dx%d: err=%.2e%n", m, n, err);
            if (err > 1e-9) throw new AssertionError("złe SVD " + m + "x" + n);
        }

        // przykład z wykładu: macierz 4x4 rzędu 2
        double[][] lecture = {{9, 9, 9, 9}, {2, 6, 10, 14}, {11, 15, 19, 23}, {32, 33, 34, 35}};
        var a2 = ops.newMatrix(4, 4);
        for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) ops.set(a2.view(), i, j, lecture[i][j]);
        var s2 = ops.newMatrix(1, 4);
        ops.svd(a2.view(), ops.newMatrix(4, 4).view(), s2.view(), ops.newMatrix(4, 4).view());
        if (ops.get(s2.view(), 0, 1) < 1 || ops.get(s2.view(), 0, 2) > 1e-9)
            throw new AssertionError("rząd przykładu z wykładu != 2");

        // delta = 0: drzewo zejdzie do pojedynczych elementów, więc kompresja bezstratna
        var img = ops.newMatrix(64, 64);
        for (int i = 0; i < 64; i++) for (int j = 0; j < 64; j++) ops.set(img.view(), i, j, rnd.nextInt(256));
        for (boolean mem : new boolean[]{false, true}) {
            var out = HMatrix.create(ops, img.view(), 1, 0, mem).decompress(ops);
            if (maxDiff(ops, out.view(), img.view()) > 1e-9) throw new AssertionError("delta=0 nie jest bezstratna");
        }

        // macierz rzędu 2: jeden liść w korzeniu, rank 2
        var low = ops.newMatrix(64, 64);
        for (int i = 0; i < 64; i++)
            for (int j = 0; j < 64; j++) ops.set(low.view(), i, j, (i + 1) * (j % 7) + Math.sin(i) * (j + 3));
        var t = HMatrix.create(ops, low.view(), 2, 1e-6, false);
        double err = maxDiff(ops, t.decompress(ops).view(), low.view());
        if (t.leaves() != 1 || t.numbers() != 2 * (64 + 64) || err > 1e-9)
            throw new AssertionError("zły liść rzędu 2, err=" + err);
        System.out.println("HMatrix: OK");
    }
}
