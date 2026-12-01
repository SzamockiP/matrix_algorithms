package compression;

import common.DoubleOps;
import common.Matrix;
import common.MatrixView;
import compression.HMatrix.Params;
import compression.HMatrix.Search;
import compression.HMatrix.Split;
import compression.HMatrix.Svd;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Image;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.stream.IntStream;

public class Main {
    private static final int N = 512;    // bok bitmapy, potęga 2 (sigma_{2^k} z polecenia)
    private static final int SCALE = 2;  // powiększenie rysunków drzew
    private static final Path OUT = Path.of("test_data", "compression");
    private static final String HEADER =
            "config,color,splits,search,svd,mem,r,channel,delta,leaves,numbers,bytes,ratio,byte_ratio,svds,splits_used,rmse,psnr,ms,muls,adds\n";

    // opcje z linii poleceń w postaci klucz=wartość, np. color=rgb splits=2x2,3x3 search=greedy svd=jacobi mem=0
    record Options(ColorSpace color, List<Split> splits, Search search, Svd svd, boolean saveMemory) {
        static Options parse(String[] args, int from) {
            var o = new Options(ColorSpace.HSV, List.of(new Split(2, 2)), Search.EXACT, Svd.RANDOM, true);
            for (int i = from; i < args.length; i++) {
                var kv = args[i].split("=", 2);
                if (kv.length != 2) throw new IllegalArgumentException("Opcja ma postać klucz=wartość: " + args[i]);
                var v = kv[1].trim();
                o = switch (kv[0]) {
                    case "color" -> new Options(ColorSpace.parse(v), o.splits, o.search, o.svd, o.saveMemory);
                    case "splits" -> new Options(o.color, Split.parse(v), o.search, o.svd, o.saveMemory);
                    case "search" -> new Options(o.color, o.splits, Search.valueOf(v.toUpperCase(Locale.ROOT)), o.svd, o.saveMemory);
                    case "svd" -> new Options(o.color, o.splits, o.search, Svd.valueOf(v.toUpperCase(Locale.ROOT)), o.saveMemory);
                    case "mem" -> new Options(o.color, o.splits, o.search, o.svd, !v.equals("0"));
                    default -> throw new IllegalArgumentException("Nieznana opcja: " + kv[0]);
                };
            }
            return o;
        }

        Options withMemory(boolean saveMemory) {
            return new Options(color, splits, search, svd, saveMemory);
        }

        String tag() {
            var s = color + "_" + Split.format(splits) + (splits.size() > 1 ? "_" + search : "") + "_" + svd;
            return s.toLowerCase(Locale.ROOT);
        }

        Params params(int r, double delta) {
            return new Params(r, delta, saveMemory, splits, svd, search);
        }
    }

    // pula wątków dla budowy drzew; null = jeden wątek (opcja threads=1)
    private static ForkJoinPool pool;

    public static void main(String[] args) throws IOException {
        Locale.setDefault(Locale.ROOT);
        // threads=N działa w każdym trybie, więc zdejmujemy ją przed resztą opcji
        int threads = Runtime.getRuntime().availableProcessors();
        var rest = new ArrayList<String>();
        for (var a : args) {
            if (a.startsWith("threads=")) threads = Integer.parseInt(a.substring(8).trim());
            else rest.add(a);
        }
        args = rest.toArray(String[]::new);
        if (threads > 1) pool = new ForkJoinPool(threads);
        switch (args.length < 1 ? "0" : args[0]) {
            case "0" -> testAll();
            case "1" -> report(Path.of(args[1]), Options.parse(args, 2));
            case "2" -> custom(Path.of(args[1]), Integer.parseInt(args[2]), new double[]{
                    Double.parseDouble(args[3]), Double.parseDouble(args[4]), Double.parseDouble(args[5])}, Options.parse(args, 6));
            case "3" -> compare(Path.of(args[1]), args, 2);
            default -> throw new IllegalArgumentException("Nieznany tryb: " + args[0]);
        }
    }

    // wszystkie rysunki do sprawozdania: oryginał, kanały, widmo, 6 konfiguracji z polecenia
    // (każda w wersji z wykładu i z oszczędzaniem pamięci)
    private static void report(Path image, Options opt) throws IOException {
        var ops = new DoubleOps();
        var img = load(image);
        var ch = opt.color.split(ops, img);
        var dir = OUT.resolve(opt.tag());
        Files.createDirectories(dir);
        var summary = dir.resolve("summary.csv");
        Files.writeString(summary, HEADER);
        save(img, dir.resolve("original.png"));
        for (int c = 0; c < 3; c++) save(gray(ops, ch.get(c)), dir.resolve(opt.color.channels.get(c) + ".png"));

        var sigma = spectrum(ch);
        var csv = new StringBuilder("k," + String.join(",", opt.color.channels) + "\n");
        for (int k = 0; k < N; k++)
            csv.append(String.format("%d,%.6e,%.6e,%.6e\n", k + 1, sigma[0][k], sigma[1][k], sigma[2][k]));
        Files.writeString(dir.resolve("singular_values.csv"), csv);

        for (boolean saveMemory : new boolean[]{false, true})
            for (int r : new int[]{1, 4})
                for (int k : new int[]{1, N, N / 2}) {  // delta = sigma_1, sigma_{2^k}, sigma_{2^k / 2}
                    var name = "r" + r + "_s" + k + (saveMemory ? "_mem" : "");
                    var rows = compress(img, ch, opt.color, params(sigma, k, r, opt.withMemory(saveMemory)), name, dir.resolve(name));
                    Files.writeString(summary, rows, StandardOpenOption.APPEND);
                }
    }

    // własne parametry: osobne delta dla każdego kanału
    private static void custom(Path image, int r, double[] delta, Options opt) throws IOException {
        var img = load(image);
        var ch = opt.color.split(new DoubleOps(), img);
        var name = String.format("custom_r%d_%.3g_%.3g_%.3g%s", r, delta[0], delta[1], delta[2], opt.saveMemory ? "_mem" : "");
        var p = new Params[3];
        for (int c = 0; c < 3; c++) p[c] = opt.params(r, delta[c]);
        var dir = OUT.resolve(opt.tag());
        Files.createDirectories(dir);
        var rows = compress(img, ch, opt.color, p, name, dir.resolve(name));
        var summary = dir.resolve("summary.csv");
        if (!Files.exists(summary)) Files.writeString(summary, HEADER);
        Files.writeString(summary, rows, StandardOpenOption.APPEND);
    }

    // Porównanie bez rysunków: wszystkie kombinacje z siatki do jednego CSV. Siatkę można zawęzić
    // opcjami klucz=wartość (listy po przecinku, zestawy podziałów po średniku), np.
    //   sets=2x2;1x2,2x1 search=greedy svd=random k=64,256 r=1,4 mem=1 color=hsv,rgb out=greedy.csv
    // Domyślnie: konfiguracje z polecenia (k = 1, 512, 256), EXACT i GREEDY, losowe SVD i Jacobi.
    private static void compare(Path image, String[] args, int from) throws IOException {
        var opt = new HashMap<String, String>();
        for (int i = from; i < args.length; i++) {
            var kv = args[i].split("=", 2);
            if (kv.length != 2) throw new IllegalArgumentException("Opcja ma postać klucz=wartość: " + args[i]);
            opt.put(kv[0], kv[1].trim());
        }
        var sets = List.of(opt.getOrDefault("sets", "2x2;3x3;4x4;1x2,2x1;2x2,3x3;2x2,4x4;2x2,3x3,4x4;1x2,2x1,2x2").split(";"));
        var searches = list(opt.getOrDefault("search", "exact,greedy")).stream().map(s -> Search.valueOf(s.toUpperCase(Locale.ROOT))).toList();
        var svds = list(opt.getOrDefault("svd", "random,jacobi")).stream().map(s -> Svd.valueOf(s.toUpperCase(Locale.ROOT))).toList();
        var colors = list(opt.getOrDefault("color", "hsv,rgb")).stream().map(ColorSpace::parse).toList();
        var ks = list(opt.getOrDefault("k", N + "," + N / 2 + ",1")).stream().map(Integer::parseInt).toList();
        var rs = list(opt.getOrDefault("r", "1,4")).stream().map(Integer::parseInt).toList();
        var mems = list(opt.getOrDefault("mem", "0,1")).stream().map(s -> !s.equals("0")).toList();

        var img = load(image);
        Files.createDirectories(OUT);
        var out = OUT.resolve(opt.getOrDefault("out", "compare.csv"));
        Files.writeString(out, HEADER);
        for (var color : colors) {
            var ch = color.split(new DoubleOps(), img);
            var sigma = spectrum(ch);
            for (boolean saveMemory : mems)
                for (int r : rs)
                    for (int k : ks)
                        for (var svd : svds)
                            for (var set : sets)
                                for (var search : searches) {
                                    var splits = Split.parse(set);
                                    // Jacobi tylko dla stałego 2x2: punkt odniesienia dla losowego SVD
                                    if (svd == Svd.JACOBI && !set.equals("2x2") && svds.size() > 1) continue;
                                    // stały podział: EXACT i GREEDY to to samo, liczymy raz
                                    if (splits.size() == 1 && search != searches.getFirst()) continue;
                                    // podziały binarne: pełne przeszukiwanie trwa minuty, tylko GREEDY
                                    if (set.contains("1x") && search == Search.EXACT && searches.size() > 1) continue;
                                    var o = new Options(color, splits, search, svd, saveMemory);
                                    var name = "r" + r + "_s" + k + (saveMemory ? "_mem" : "");
                                    var rows = compress(img, ch, color, params(sigma, k, r, o), name, null);
                                    Files.writeString(out, rows, StandardOpenOption.APPEND);
                                }
        }
    }

    private static List<String> list(String csv) {
        return List.of(csv.split(","));
    }

    // delta = sigma_k całego kanału, osobno dla każdego kanału
    private static Params[] params(double[][] sigma, int k, int r, Options opt) {
        var p = new Params[3];
        for (int c = 0; c < 3; c++) p[c] = opt.params(r, sigma[c][k - 1]);
        return p;
    }

    // pełne SVD (Jacobi) każdego kanału: widmo do wykresu i progi delta
    private static double[][] spectrum(List<Matrix<double[]>> ch) {
        long t = System.nanoTime();
        var sigma = new double[3][N];
        IntStream.range(0, 3).parallel().forEach(c -> {
            var ops = new DoubleOps();
            var s = ops.newMatrix(1, N);
            ops.svd(ch.get(c).view(), ops.newMatrix(N, N).view(), s.view(), ops.newMatrix(N, N).view());
            for (int k = 0; k < N; k++) sigma[c][k] = ops.get(s.view(), 0, k);
        });
        System.out.printf("SVD całych kanałów: %d ms%n", ms(t));
        return sigma;
    }

    // Kompresja 3 kanałów (równolegle), dekompresja, błędy i wiersze CSV. dir == null: bez rysunków.
    // Wiersz na kanał (rmse i psnr w jednostkach kanału 0..255) i wiersz "all" (psnr bitmapy w RGB).
    // ratio = liczby / piksele (miara z wykładu), byte_ratio = bajty liści (float) / bajty oryginału
    // (1 bajt na piksel na kanał): > 1 znaczy, że "kompresja" zajmuje więcej niż bitmapa.
    private static String compress(BufferedImage img, List<Matrix<double[]>> ch, ColorSpace color, Params[] p,
                                   String name, Path dir) throws IOException {
        var ops = new DoubleOps[]{new DoubleOps(), new DoubleOps(), new DoubleOps()};  // osobne liczniki na kanał
        var time = new long[3];  // przy wielu wątkach kanały liczą się naraz, więc to czasy nakładające się
        var tree = new HMatrix[3];
        long t0 = System.nanoTime();
        var tasks = new ArrayList<ForkJoinTask<?>>();
        for (int c = 0; c < 3; c++) {
            final int k = c;
            Runnable job = () -> {
                long t = System.nanoTime();
                tree[k] = HMatrix.create(ops[k], ch.get(k).view(), p[k], pool);
                time[k] = ms(t);
            };
            // pool == null: wszystko w jednym wątku; inaczej kanały to 3 zadania w tej samej puli co drzewa
            if (pool == null) job.run();
            else tasks.add(pool.submit(job));
        }
        for (var t : tasks) t.join();
        long total = ms(t0);

        var out = new ArrayList<Matrix<double[]>>();
        var rows = new StringBuilder();
        var prefix = String.format("%s,%s,%s,%s,%s,%d,%d", name, color, Split.format(p[0].splits()), p[0].search(), p[0].svd(),
                p[0].saveMemory() ? 1 : 0, p[0].maxRank());
        long numbers = 0, bytes = 0, svds = 0, muls = 0, adds = 0;
        for (int c = 0; c < 3; c++) {
            long m = ops[c].muls.sum(), a = ops[c].adds.sum();  // przed dekompresją: koszt samej kompresji
            out.add(tree[c].decompress(ops[c]));
            double rmse = rmse(ops[c], out.get(c).view(), ch.get(c).view());
            rows.append(String.format("%s,%s,%.6e,%d,%d,%d,%.4f,%.4f,%d,%s,%.4f,%.3f,%d,%d,%d\n", prefix, color.channels.get(c),
                    p[c].delta(), tree[c].leaves(), tree[c].numbers(), tree[c].bytes(),
                    tree[c].numbers() / (double) (N * N), tree[c].bytes() / (double) (N * N), tree[c].svdCalls, tree[c].splitUsage(), rmse, psnr(rmse),
                    time[c], m, a));
            numbers += tree[c].numbers();
            bytes += tree[c].bytes();
            svds += tree[c].svdCalls;
            muls += m;
            adds += a;
        }
        var rgb = color.join(ops[0], out);
        double rmse = rmse(img, rgb);
        rows.append(String.format("%s,all,,,%d,%d,%.4f,%.4f,%d,,%.4f,%.3f,%d,%d,%d\n", prefix, numbers, bytes,
                numbers / (3.0 * N * N), bytes / (3.0 * N * N), svds, rmse, psnr(rmse), total, muls, adds));

        if (dir != null) {
            Files.createDirectories(dir);
            save(rgb, dir.resolve("rgb.png"));
            for (int c = 0; c < 3; c++) {
                var n = color.channels.get(c);
                save(gray(ops[c], out.get(c)), dir.resolve(n + ".png"));
                save(drawTree(tree[c]), dir.resolve("tree_" + n + ".png"));
                save(grid(rgb, tree[c]), dir.resolve("grid_" + n + ".png"));
            }
        }
        System.out.printf("%s %s %s %s %s: %d ms, %.1f%% liczb, %.1f%% bajtów, PSNR %.2f dB%n", name, color,
                Split.format(p[0].splits()), p[0].search(), p[0].svd(), total, 100 * numbers / (3.0 * N * N), 100 * bytes / (3.0 * N * N), psnr(rmse));
        return rows.toString();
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

    private static BufferedImage gray(DoubleOps ops, Matrix<double[]> a) {
        var img = new BufferedImage(a.cols(), a.rows(), BufferedImage.TYPE_BYTE_GRAY);
        var raster = img.getRaster();
        for (int y = 0; y < a.rows(); y++)
            for (int x = 0; x < a.cols(); x++)
                raster.setSample(x, y, 0, (int) Math.round(ColorSpace.clamp(ops.get(a.view(), y, x))));
        return img;
    }

    private static BufferedImage drawTree(HMatrix tree) {
        var img = new BufferedImage(tree.cols * SCALE + 1, tree.rows * SCALE + 1, BufferedImage.TYPE_BYTE_GRAY);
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
        var img = new BufferedImage(tree.cols * SCALE + 1, tree.rows * SCALE + 1, BufferedImage.TYPE_INT_RGB);
        var g = img.createGraphics();
        g.drawImage(rgb, 0, 0, tree.cols * SCALE, tree.rows * SCALE, null);
        g.setColor(new Color(255, 0, 0, 160));
        tree.draw(g, SCALE, false);
        g.dispose();
        return img;
    }

    private static void save(BufferedImage img, Path path) throws IOException {
        ImageIO.write(img, "png", path.toFile());
    }

    private static long ms(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    // PSNR w dB dla wartości 0..255; nieskończoność przy rmse = 0
    private static double psnr(double rmse) {
        return 20 * Math.log10(255 / rmse);
    }

    // RMSE kanału po dekompresji; wartości obcinamy do 0..255 jak przy rysowaniu
    private static double rmse(DoubleOps ops, MatrixView<double[]> x, MatrixView<double[]> y) {
        double sum = 0;
        for (int i = 0; i < x.rows(); i++)
            for (int j = 0; j < x.cols(); j++) {
                double d = ColorSpace.clamp(ops.get(x, i, j)) - ops.get(y, i, j);
                sum += d * d;
            }
        return Math.sqrt(sum / ((double) x.rows() * x.cols()));
    }

    // RMSE dwóch bitmap po wszystkich trzech składowych RGB
    private static double rmse(BufferedImage a, BufferedImage b) {
        double sum = 0;
        for (int y = 0; y < a.getHeight(); y++)
            for (int x = 0; x < a.getWidth(); x++) {
                int p = a.getRGB(x, y), q = b.getRGB(x, y);
                for (int shift = 0; shift <= 16; shift += 8) {
                    int d = ((p >> shift) & 255) - ((q >> shift) & 255);
                    sum += d * d;
                }
            }
        return Math.sqrt(sum / (3.0 * a.getWidth() * a.getHeight()));
    }

    // max |x - y| po elementach
    private static double maxDiff(DoubleOps ops, MatrixView<double[]> x, MatrixView<double[]> y) {
        double err = 0;
        for (int i = 0; i < x.rows(); i++)
            for (int j = 0; j < x.cols(); j++) err = Math.max(err, Math.abs(ops.get(x, i, j) - ops.get(y, i, j)));
        return err;
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    // sprawdzenie SVD (pełne, obcięte, losowe), drzewa (podziały, przeszukiwanie) i przestrzeni barw
    private static void testAll() {
        var ops = new DoubleOps();
        var rnd = new Random(42);
        // ostatni przypadek to blok wewnątrz większej macierzy: widok z innym krokiem wiersza niż jego szerokość
        var big = ops.random(80, 90, 0, 255, rnd);
        var cases = new ArrayList<MatrixView<double[]>>();
        for (int[] dim : new int[][]{{7, 5}, {5, 7}, {64, 64}, {1, 6}, {6, 1}})
            cases.add(ops.random(dim[0], dim[1], 0, 255, rnd).view());
        cases.add(big.view().block(10, 20, 33, 41));

        for (var a : cases) {
            int m = a.rows(), n = a.cols(), k = Math.min(m, n);
            var u = ops.newMatrix(m, k);
            var s = ops.newMatrix(1, k);
            var v = ops.newMatrix(n, k);
            ops.svd(a, u.view(), s.view(), v.view());
            double err = maxDiff(ops, product(ops, u, s, v).view(), a);

            // U^T U = I oraz V^T V = I
            for (int p = 0; p < k; p++) {
                check(p == 0 || ops.get(s.view(), 0, p) <= ops.get(s.view(), 0, p - 1), "nieposortowane s");
                for (int q = 0; q < k; q++) {
                    double uu = 0, vv = 0, id = p == q ? 1 : 0;
                    for (int i = 0; i < m; i++) uu += ops.get(u.view(), i, p) * ops.get(u.view(), i, q);
                    for (int j = 0; j < n; j++) vv += ops.get(v.view(), j, p) * ops.get(v.view(), j, q);
                    err = Math.max(err, Math.max(Math.abs(uu - id), Math.abs(vv - id)));
                }
            }
            System.out.printf("SVD %dx%d: err=%.2e%n", m, n, err);
            check(err <= 1e-9, "złe SVD " + m + "x" + n);

            // obcięte SVD (Jacobi): te same pierwsze trójki co pełne
            int t = Math.max(1, k / 2);
            var st = ops.newMatrix(1, t);
            var ut = ops.newMatrix(m, t);
            ops.svd(a, ut.view(), st.view(), ops.newMatrix(n, t).view());
            for (int l = 0; l < t; l++)
                check(Math.abs(ops.get(st.view(), 0, l) - ops.get(s.view(), 0, l)) <= 1e-9, "obcięte SVD != pełne");
        }

        // przykład z wykładu: macierz 4x4 rzędu 2
        double[][] lecture = {{9, 9, 9, 9}, {2, 6, 10, 14}, {11, 15, 19, 23}, {32, 33, 34, 35}};
        var a2 = ops.newMatrix(4, 4);
        for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) ops.set(a2.view(), i, j, lecture[i][j]);
        var s2 = ops.newMatrix(1, 4);
        ops.svd(a2.view(), ops.newMatrix(4, 4).view(), s2.view(), ops.newMatrix(4, 4).view());
        check(ops.get(s2.view(), 0, 1) >= 1 && ops.get(s2.view(), 0, 2) <= 1e-9, "rząd przykładu z wykładu != 2");

        testRandomizedSvd(ops, rnd);
        testTree(ops, rnd);
        testColors(rnd);
        System.out.println("Wszystko OK");
    }

    // U * diag(s) * V^T
    private static Matrix<double[]> product(DoubleOps ops, Matrix<double[]> u, Matrix<double[]> s, Matrix<double[]> v) {
        int m = u.rows(), n = v.rows(), k = s.cols();
        var us = ops.newMatrix(m, k);
        var vt = ops.newMatrix(k, n);
        for (int i = 0; i < m; i++)
            for (int l = 0; l < k; l++) ops.set(us.view(), i, l, ops.get(u.view(), i, l) * ops.get(s.view(), 0, l));
        for (int l = 0; l < k; l++)
            for (int j = 0; j < n; j++) ops.set(vt.view(), l, j, ops.get(v.view(), j, l));
        var prod = ops.newMatrix(m, n);
        ops.multiply(us.view(), vt.view(), prod.view());
        return prod;
    }

    // macierz m x n = suma rank-1 sigma_l * x_l y_l^T (losowe x, y), sigma_l = scale * decay^l
    private static Matrix<double[]> decaying(DoubleOps ops, int m, int n, int terms, double scale, double decay, Random rnd) {
        var a = ops.newMatrix(m, n);
        for (int l = 0; l < terms; l++) {
            double sigma = scale * Math.pow(decay, l);
            double[] x = new double[m], y = new double[n];
            for (int i = 0; i < m; i++) x[i] = rnd.nextGaussian();
            for (int j = 0; j < n; j++) y[j] = rnd.nextGaussian();
            for (int i = 0; i < m; i++)
                for (int j = 0; j < n; j++) ops.set(a.view(), i, j, ops.get(a.view(), i, j) + sigma * x[i] * y[j]);
        }
        return a;
    }

    private static void testRandomizedSvd(DoubleOps ops, Random rnd) {
        // dokładny rząd 3: losowe SVD na 3 trójkach odtwarza macierz (też jako blok w większej macierzy)
        var big = ops.newMatrix(150, 130);
        var low = decaying(ops, 120, 90, 3, 100, 0.5, rnd);
        ops.copy(low.view(), big.view().block(15, 25, 120, 90));
        for (var a : List.of(low.view(), big.view().block(15, 25, 120, 90))) {
            var u = ops.newMatrix(120, 3);
            var s = ops.newMatrix(1, 3);
            var v = ops.newMatrix(90, 3);
            ops.randomizedSvd(a, u.view(), s.view(), v.view(), 8, 2, new Random(1));
            double err = maxDiff(ops, product(ops, u, s, v).view(), a);
            System.out.printf("losowe SVD rzędu 3: err=%.2e%n", err);
            check(err <= 1e-8, "losowe SVD nie odtwarza macierzy rzędu 3");
        }

        // szybko malejące widmo: 5 największych sigma jak w Jacobim
        var a = decaying(ops, 200, 160, 40, 1000, 0.6, rnd);
        int t = 5;
        var sj = ops.newMatrix(1, t);
        ops.svd(a.view(), ops.newMatrix(200, t).view(), sj.view(), ops.newMatrix(160, t).view());
        var sr = ops.newMatrix(1, t);
        ops.randomizedSvd(a.view(), ops.newMatrix(200, t).view(), sr.view(), ops.newMatrix(160, t).view(), 8, 2, new Random(1));
        double rel = 0;
        for (int l = 0; l < t; l++)
            rel = Math.max(rel, Math.abs(ops.get(sr.view(), 0, l) / ops.get(sj.view(), 0, l) - 1));
        System.out.printf("losowe SVD, 5 największych sigma: błąd względny %.2e%n", rel);
        check(rel <= 1e-6, "losowe SVD daje złe sigma");
    }

    private static void testTree(DoubleOps ops, Random rnd) {
        // delta = 0: drzewo schodzi aż do bloków rzędu <= r, więc kompresja jest bezstratna (z dokładnością float).
        // Nieparzyste wymiary: podziały 3x3 i 4x4 trafiają na bloki mniejsze niż podział.
        var img = ops.newMatrix(50, 37);
        for (int i = 0; i < 50; i++) for (int j = 0; j < 37; j++) ops.set(img.view(), i, j, rnd.nextInt(256));
        for (var set : List.of("2x2", "3x3", "4x4", "2x3", "1x2,2x1", "2x2,3x3"))
            for (var svd : Svd.values())
                for (var search : Search.values()) {
                    checkLossless(ops, img, new Params(1, 0, false, Split.parse(set), svd, search));
                    checkLossless(ops, img, new Params(1, 0, true, Split.parse(set), svd, search));
                }

        // macierz rzędu 2: jeden liść w korzeniu, rank 2
        var low = ops.newMatrix(64, 64);
        for (int i = 0; i < 64; i++)
            for (int j = 0; j < 64; j++) ops.set(low.view(), i, j, (i + 1) * (j % 7) + Math.sin(i) * (j + 3));
        for (var svd : Svd.values()) {
            var t = HMatrix.create(ops, low.view(), new Params(2, 1e-6, false, List.of(new Split(2, 2)), svd));
            double err = maxDiff(ops, t.decompress(ops).view(), low.view());
            check(t.leaves() == 1 && t.numbers() == 2 * (64 + 64) && err <= 1e-3, "zły liść rzędu 2 (" + svd + "), err=" + err);
        }

        // delta = sigma_1 z pełnego Jacobiego (jak w raporcie): korzeń to liść rzędu 1, a nie zerowy,
        // także gdy liść liczy losowe SVD, które daje sigma_1 z innym błędem zaokrąglenia
        var s1 = ops.newMatrix(1, 1);
        ops.svd(img.view(), ops.newMatrix(50, 1).view(), s1.view(), ops.newMatrix(37, 1).view());
        for (var svd : Svd.values()) {
            var t = HMatrix.create(ops, img.view(), new Params(1, ops.get(s1.view(), 0, 0), false, List.of(new Split(2, 2)), svd));
            check(t.leaves() == 1 && t.numbers() == 50 + 37, "delta = sigma_1 nie daje liścia rzędu 1 (" + svd + ")");
        }

        // macierz zerowa: jeden liść zerowy bez SVD
        var zero = HMatrix.create(ops, ops.newMatrix(40, 40).view(), 1, 1, true);
        check(zero.leaves() == 1 && zero.numbers() == 0 && zero.svdCalls == 0, "zła macierz zerowa");

        // podział adaptacyjny: nigdy więcej liczb niż którykolwiek stały podział z listy
        // (Jacobi, żeby drzewa nie zależały od losowania). Obraz: gładkie tło + kilka prostokątów + szum.
        var a = decaying(ops, 96, 96, 6, 2000, 0.5, rnd);
        for (int i = 20; i < 50; i++) for (int j = 30; j < 70; j++) ops.set(a.view(), i, j, 200 + rnd.nextInt(30));
        for (boolean mem : new boolean[]{false, true}) {
            long best = Long.MAX_VALUE;
            for (var set : List.of("2x2", "3x3"))
                best = Math.min(best, HMatrix.create(ops, a.view(), new Params(2, 20, mem, Split.parse(set), Svd.JACOBI)).numbers());
            var adaptive = HMatrix.create(ops, a.view(), new Params(2, 20, mem, Split.parse("2x2,3x3"), Svd.JACOBI));
            System.out.printf("adaptacyjny 2x2+3x3 (mem=%b): %d liczb, najlepszy stały: %d, podziały: %s%n",
                    mem, adaptive.numbers(), best, adaptive.splitUsage());
            check(adaptive.numbers() <= best, "adaptacyjny podział gorszy od stałego");
            // GREEDY nie ma takiej gwarancji (patrzy jeden poziom w dół), tylko wypisujemy
            var greedy = HMatrix.create(ops, a.view(), new Params(2, 20, mem, Split.parse("2x2,3x3"), Svd.JACOBI, Search.GREEDY));
            System.out.printf("  GREEDY: %d liczb, %d SVD (EXACT: %d SVD)%n", greedy.numbers(), greedy.svdCalls, adaptive.svdCalls);
        }
        // równolegle = dokładnie to samo drzewo co sekwencyjnie (ziarno losowego SVD z położenia bloku,
        // przycinanie EXACT słabsze, ale wybór ten sam), dla każdego trybu
        var b = decaying(ops, 230, 190, 8, 3000, 0.6, rnd);
        for (int i = 60; i < 140; i++) for (int j = 20; j < 90; j++) ops.set(b.view(), i, j, rnd.nextInt(256));
        try (var pool = new ForkJoinPool(4)) {
            for (var set : List.of("2x2", "2x2,3x3", "1x2,2x1"))
                for (var svd : Svd.values())
                    for (var search : Search.values())
                        for (boolean mem : new boolean[]{false, true}) {
                            // te dwa przypadki są wolne (Jacobi, pełne przeszukiwanie podziałów binarnych),
                            // a nic nowego nie sprawdzają
                            if (svd == Svd.JACOBI && !set.equals("2x2")) continue;
                            if (search == Search.EXACT && set.contains("1x2")) continue;
                            var p = new Params(3, 15, mem, Split.parse(set), svd, search);
                            var seq = HMatrix.create(ops, b.view(), p);
                            var par = HMatrix.create(ops, b.view(), p, pool);
                            check(seq.numbers() == par.numbers() && seq.leaves() == par.leaves()
                                    && seq.splitUsage().equals(par.splitUsage())
                                    && maxDiff(ops, seq.decompress(ops).view(), par.decompress(ops).view()) == 0,
                                    "równolegle != sekwencyjnie: " + p);
                        }
        }
        System.out.println("HMatrix: OK (też równolegle)");
    }

    // drzewo odtwarza img (delta = 0) i jego liście pokrywają img bez dziur, zakładek i pustych bloków
    private static void checkLossless(DoubleOps ops, Matrix<double[]> img, Params p) {
        var t = HMatrix.create(ops, img.view(), p);
        double err = maxDiff(ops, t.decompress(ops).view(), img.view());
        long[] area = {0};
        boolean[] empty = {false};
        t.forEachLeaf((_, _, _, h, w) -> {
            area[0] += (long) h * w;
            empty[0] |= h == 0 || w == 0;
        });
        check(err <= 1e-3, "delta=0 nie jest bezstratna: " + p + " err=" + err);
        check(area[0] == (long) img.rows() * img.cols() && !empty[0], "liście nie pokrywają macierzy: " + p);
    }

    private static void testColors(Random rnd) {
        var ops = new DoubleOps();
        var img = new BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 30; y++) for (int x = 0; x < 40; x++) img.setRGB(x, y, rnd.nextInt(1 << 24));
        check(rmse(img, ColorSpace.RGB.join(ops, ColorSpace.RGB.split(ops, img))) == 0, "RGB nie jest bezstratne");
        // HSV zaokrąglone do 0..255 traci trochę dokładności (szczególnie odcień ciemnych pikseli)
        double hsv = rmse(img, ColorSpace.HSV.join(ops, ColorSpace.HSV.split(ops, img)));
        System.out.printf("RGB -> HSV -> RGB: RMSE %.3f%n", hsv);
        check(hsv < 2, "HSV traci za dużo");
        System.out.println("ColorSpace: OK");
    }
}
