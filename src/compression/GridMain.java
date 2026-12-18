package compression;

import common.DoubleOps;
import common.Matrix;
import common.MatrixView;
import compression.HMatrix.Params;
import compression.HMatrix.Split;
import compression.HMatrix.Svd;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ForkJoinPool;

// Zadanie 4: macierz siatki 3D, jej kompresja (zadanie 3) oraz H * x i H * H
public class GridMain {
    private static final Path OUT = Path.of("test_data", "grid");

    // konfiguracja kompresji: r, delta i liście gęste (mem=1 z zadania 3)
    private record Config(int r, double delta, boolean mem) {
        Config(int r, double delta) { this(r, delta, false); }
        Params params() { return new Params(r, delta, mem); }
        String tag() { return String.format("r%d_d%s%s", r, delta < 1e-3 ? "0" : String.valueOf(delta), mem ? "_mem" : ""); }
    }

    // 1e-6: praktycznie bezstratnie (poniżej są tylko błędy zaokrągleń), większe delta wyrzucają małe elementy
    private static final List<Config> CONFIGS = List.of(
            new Config(1, 1e-6), new Config(2, 1e-6), new Config(4, 1e-6), new Config(8, 1e-6), new Config(16, 1e-6),
            new Config(1, 0.1), new Config(1, 0.5), new Config(4, 1),
            new Config(1, 1e-6, true), new Config(2, 1e-6, true), new Config(4, 1e-6, true),
            new Config(8, 1e-6, true), new Config(16, 1e-6, true));

    public static void main(String[] args) throws IOException {
        Locale.setDefault(Locale.ROOT);
        switch (args.length < 1 ? "0" : args[0]) {
            case "0" -> testAll();
            case "1" -> report(args.length < 2 ? 4 : Integer.parseInt(args[1]));
            default -> throw new IllegalArgumentException("Nieznany tryb: " + args[0]);
        }
    }

    // Macierz sąsiedztwa siatki n x n x n, n = 2^k. Wierzchołek (x, y, z) ma numer z n^2 + y n + x.
    // W wierszu niezerowe (losowe z (0, 1]) są kolumny wierzchołków połączonych z nim krawędzią sześcianu.
    static Matrix<double[]> grid(DoubleOps ops, int k, Random rnd) {
        int n = 1 << k, size = n * n * n;
        var a = ops.newMatrix(size, size);
        for (int z = 0; z < n; z++)
            for (int y = 0; y < n; y++)
                for (int x = 0; x < n; x++) {
                    int row = (z * n + y) * n + x;
                    if (z > 0) ops.set(a.view(), row, row - n * n, 1 - rnd.nextDouble());
                    if (y > 0) ops.set(a.view(), row, row - n, 1 - rnd.nextDouble());
                    if (x > 0) ops.set(a.view(), row, row - 1, 1 - rnd.nextDouble());
                    if (x < n - 1) ops.set(a.view(), row, row + 1, 1 - rnd.nextDouble());
                    if (y < n - 1) ops.set(a.view(), row, row + n, 1 - rnd.nextDouble());
                    if (z < n - 1) ops.set(a.view(), row, row + n * n, 1 - rnd.nextDouble());
                }
        return a;
    }

    // Dla k <= 4 porównanie z macierzami gęstymi. Dla k = 5 sama A to 8 GB (java -Xmx20g), więc bez rysunków
    // i bez gęstych A^2 oraz A~: kwadrat sprawdzamy na wektorze, H^2 x wobec A (A x).
    private static void report(int maxK) throws IOException {
        Files.createDirectories(OUT);
        var csv = new StringBuilder("k,n,r,delta,mem,leaves,nonzero_leaves,numbers,compress_ms,vec_ns,dense_vec_ns,vec_err,"
                + "sq_ns,sq_muls,sq_leaves,sq_nonzero_leaves,sq_numbers,sq_vec_err,"
                + "err_matrix,vec_err_dec,dense_sq_ns,sq_err,sq_err_dec,vec_norm,sq_norm\n");
        try (var pool = new ForkJoinPool()) {
            for (int k = 2; k <= maxK; k++) {
                boolean dense = k <= 4;
                var ops = new DoubleOps();
                var rnd = new Random(42);
                var a = grid(ops, k, rnd);
                int n = a.rows();
                var x = new double[n];
                for (int i = 0; i < n; i++) x[i] = rnd.nextDouble();
                var ax = times(ops, a, x);
                var aax = times(ops, a, ax);
                var sink = new double[1];
                long denseVec = median(() -> sink[0] += times(ops, a, x)[0], 500_000_000L);
                long denseSq = 0;
                double sqNorm = 0;
                var a2 = dense ? ops.newMatrix(n, n) : null;
                if (dense) {
                    denseSq = median(() -> ops.multiply(a.view(), a.view(), a2.view()), 500_000_000L);
                    sqNorm = squaredDiff(ops, a2.view(), ops.newMatrix(n, n).view());
                    save(spy(ops, a), OUT.resolve("k" + k + "_spy.png"));
                }

                for (var c : CONFIGS) {
                    long t = System.nanoTime();
                    var h = HMatrix.create(new DoubleOps(), a.view(), c.params(), pool);
                    long compress = (System.nanoTime() - t) / 1_000_000;

                    // równoległa budowa rozrzuca węzły po stercie; pełne GC układa drzewo obok siebie.
                    // Bez tego czas H * x dla k = 5 zmieniał się 2-3 razy między podobnymi drzewami.
                    System.gc();
                    var hx = HArithmetic.multiply(h, x);
                    long vec = median(() -> sink[0] += HArithmetic.multiply(h, x)[0], 1_000_000_000L);

                    var counter = new DoubleOps();
                    var h2 = HArithmetic.multiply(counter, h, h);
                    long muls = counter.muls.sum();
                    long sq = median(() -> sink[0] += HArithmetic.multiply(counter, h, h).rows, 3_000_000_000L);

                    var row = String.format("%d,%d,%d,%g,%d,%d,%d,%d,%d,%d,%d,%.3e,%d,%d,%d,%d,%d,%.3e,",
                            k, n, c.r, c.delta, c.mem ? 1 : 0, h.leaves(), nonzero(h), h.numbers(), compress, vec, denseVec, squaredDiff(ax, hx),
                            sq, muls, h2.leaves(), nonzero(h2), h2.numbers(), squaredDiff(aax, HArithmetic.multiply(h2, x)));
                    if (dense) {
                        // macierz gęsta A~ odtworzona z drzewa: działania na drzewie wobec tych samych działań na A~
                        var dec = h.decompress(ops);
                        var full = h2.decompress(ops);
                        var dec2 = ops.newMatrix(n, n);
                        ops.multiply(dec.view(), dec.view(), dec2.view());
                        row += String.format("%.3e,%.3e,%d,%.3e,%.3e,%.3e,%.3e\n",
                                squaredDiff(ops, a.view(), dec.view()), squaredDiff(times(ops, dec, x), hx), denseSq,
                                squaredDiff(ops, a2.view(), full.view()), squaredDiff(ops, dec2.view(), full.view()),
                                squaredDiff(ax, new double[n]), sqNorm);
                        save(draw(h), OUT.resolve("k" + k + "_" + c.tag() + ".png"));
                        save(draw(h2), OUT.resolve("k" + k + "_" + c.tag() + "_sq.png"));
                    } else row += ",,,,,,\n";
                    System.out.print(row);
                    csv.append(row);
                    Files.writeString(OUT.resolve("results.csv"), csv);
                }
            }
        }
    }

    // Mediana czasu w ns. Najpierw rozgrzewka JIT przez budget/2, potem pomiary przez budget (co najmniej 3).
    // Krótkie zadania mierzymy paczkami po co najmniej ~20 us, bo nanoTime ma na Windows krok 100 ns.
    private static long median(Runnable job, long budget) {
        long start = System.nanoTime(), runs = 0;
        do { job.run(); runs++; } while (System.nanoTime() - start < budget / 2);
        if (runs == 1 && System.nanoTime() - start > 10 * budget) return System.nanoTime() - start;  // długie: jeden pomiar
        int batch = (int) Math.max(1, 20_000 * runs / (System.nanoTime() - start) + 1);
        var times = new long[1_000_000];
        int count = 0;
        start = System.nanoTime();
        while (count < 3 || count < times.length && System.nanoTime() - start < budget) {
            long t = System.nanoTime();
            for (int b = 0; b < batch; b++) job.run();
            times[count++] = (System.nanoTime() - t) / batch;
        }
        Arrays.sort(times, 0, count);
        return times[count / 2];
    }

    private static int nonzero(HMatrix h) {
        int[] count = {0};
        h.forEachLeaf((leaf, _, _, _, _) -> { if (!(leaf instanceof HMatrix.Zero)) count[0]++; });
        return count[0];
    }

    // a * x dla macierzy gęstej
    private static double[] times(DoubleOps ops, Matrix<double[]> a, double[] x) {
        var y = ops.newMatrix(a.rows(), 1);
        ops.multiply(a.view(), ops.wrap(x, a.cols(), 1).view(), y.view());
        var out = new double[a.rows()];
        for (int i = 0; i < out.length; i++) out[i] = ops.get(y.view(), i, 0);
        return out;
    }

    // suma kwadratów różnic, jak w poleceniu
    private static double squaredDiff(double[] x, double[] y) {
        double sum = 0;
        for (int i = 0; i < x.length; i++) sum += (x[i] - y[i]) * (x[i] - y[i]);
        return sum;
    }

    private static double squaredDiff(DoubleOps ops, MatrixView<double[]> x, MatrixView<double[]> y) {
        double sum = 0;
        for (int i = 0; i < x.rows(); i++)
            for (int j = 0; j < x.cols(); j++) {
                double d = ops.get(x, i, j) - ops.get(y, i, j);
                sum += d * d;
            }
        return sum;
    }

    // rysowacz z zadania 3; powiększenie tak, żeby rysunek miał ok. 2048 pikseli (dla 4096: 1 piksel na element)
    private static BufferedImage draw(HMatrix h) {
        int scale = Math.max(1, 2048 / h.rows);
        var img = canvas(h.rows * scale + 1);
        var g = img.createGraphics();
        g.setColor(Color.BLACK);
        h.draw(g, scale, true);
        g.dispose();
        return img;
    }

    // wzór niezerowych elementów macierzy gęstej
    private static BufferedImage spy(DoubleOps ops, Matrix<double[]> a) {
        int scale = Math.max(1, 2048 / a.rows());
        var img = canvas(a.rows() * scale + 1);
        var g = img.createGraphics();
        g.setColor(Color.BLACK);
        int dot = Math.max(scale, a.rows() / 512);  // na rysunku w raporcie punkt 1 x 1 byłby niewidoczny
        for (int i = 0; i < a.rows(); i++)
            for (int j = 0; j < a.cols(); j++)
                if (ops.get(a.view(), i, j) != 0) g.fillRect(j * scale, i * scale, dot, dot);
        g.drawRect(0, 0, img.getWidth() - 1, img.getHeight() - 1);
        g.dispose();
        return img;
    }

    private static BufferedImage canvas(int side) {
        var img = new BufferedImage(side, side, BufferedImage.TYPE_BYTE_BINARY);
        var g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, side, side);
        g.dispose();
        return img;
    }

    private static void save(BufferedImage img, Path path) throws IOException {
        ImageIO.write(img, "png", path.toFile());
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private static void testAll() {
        var ops = new DoubleOps();
        var rnd = new Random(7);

        // topologia: 6 n^2 (n - 1) krawędzi skierowanych, zera na przekątnej, sąsiedztwo symetryczne
        var g = grid(ops, 2, rnd);
        int nnz = 0;
        for (int i = 0; i < 64; i++) {
            check(ops.get(g.view(), i, i) == 0, "niezerowa przekątna");
            for (int j = 0; j < 64; j++) {
                boolean edge = ops.get(g.view(), i, j) != 0;
                if (edge) nnz++;
                check(edge == (ops.get(g.view(), j, i) != 0), "niesymetryczne sąsiedztwo");
                int d = Math.abs(i % 4 - j % 4) + Math.abs(i / 4 % 4 - j / 4 % 4) + Math.abs(i / 16 - j / 16);
                check(edge == (d == 1), "zły sąsiad");
            }
        }
        check(nnz == 6 * 16 * 3, "zła liczba krawędzi");

        // gęsta losowa, siatka, siatka + gładkie tło (duże liście obok małych); też rozmiar, który nie jest potęgą 2
        var dense = ops.random(50, 50, -1, 1, rnd);
        var mixed = grid(ops, 2, rnd);
        for (int i = 0; i < 64; i++)
            for (int j = 32; j < 64; j++) ops.set(mixed.view(), i, j, (i + 1) * (j + 2) / 1000.0);
        for (var a : List.of(dense, g, mixed))
            for (var split : List.of("2x2", "3x3"))
                for (boolean mem : new boolean[]{false, true})
                    for (int r : new int[]{1, 2, 5}) {
                        var p = new Params(r, 1e-6, mem, Split.parse(split), Svd.RANDOM);
                        checkArithmetic(ops, a, p, rnd);
                    }

        // mem=1, r=1: H^2 trzyma jedną liczbę na każdy niezerowy element A^2 (wzór w sprawozdaniu: 688 dla k = 2)
        var hm = HMatrix.create(ops, g.view(), new Params(1, 1e-6, true));
        check(HArithmetic.multiply(ops, hm, hm).numbers() == 688, "mem=1: za duże H^2");

        // zero * cokolwiek = jeden liść zerowy
        var zero = HMatrix.create(ops, ops.newMatrix(64, 64).view(), new Params(1, 1e-6, false));
        var h = HMatrix.create(ops, g.view(), new Params(1, 1e-6, false));
        check(HArithmetic.multiply(ops, zero, h).numbers() == 0 && HArithmetic.multiply(ops, h, zero).leaves() == 1, "0 * H != 0");
        // A + (-A) = 0: liście mają się skasować, a nie zostać z wartościami rzędu 1e-8
        var minus = ops.newMatrix(64, 64);
        ops.negate(g.view(), minus.view());
        check(HArithmetic.add(ops, h, HMatrix.create(ops, minus.view(), h.params)).leaves() == 1, "A - A != 0");
        System.out.println("Wszystko OK");
    }

    // H x, H + H^2 i H^2 w porównaniu z macierzami gęstymi; wynik ma spełniać warunek rzędu
    private static void checkArithmetic(DoubleOps ops, Matrix<double[]> a, Params p, Random rnd) {
        int n = a.rows();
        var h = HMatrix.create(ops, a.view(), p);
        var x = new double[n];
        for (int i = 0; i < n; i++) x[i] = rnd.nextGaussian();
        double vec = squaredDiff(times(ops, a, x), HArithmetic.multiply(h, x));

        var a2 = ops.newMatrix(n, n);
        ops.multiply(a.view(), a.view(), a2.view());
        var h2 = HArithmetic.multiply(ops, h, h);
        double square = squaredDiff(ops, a2.view(), h2.decompress(ops).view());

        var sum = ops.newMatrix(n, n);
        ops.add(a.view(), a2.view(), sum.view());
        double add = squaredDiff(ops, sum.view(), HArithmetic.add(ops, h, h2).decompress(ops).view());
        check(vec < 1e-6 && square < 1e-6 && add < 1e-6, p + ": " + vec + " " + square + " " + add);
        h2.forEachLeaf((leaf, _, _, rows, cols) -> {
            if (leaf instanceof HMatrix.LowRank lr && !p.saveMemory())
                check(lr.u().length / rows <= p.maxRank(), "za duży rząd liścia");
            if (leaf instanceof HMatrix.LowRank lr && p.saveMemory())
                check(lr.u().length + lr.dv().length < rows * cols, "mem=1: liść większy niż blok");
        });
    }
}
