package compression;

import common.DoubleOps;
import common.MatrixView;

import java.awt.Graphics2D;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Collectors;

// Skompresowana macierz rows x cols: drzewo bloków.
// Węzły nie pamiętają położenia ani rozmiaru swojego bloku. Liczymy je przy schodzeniu od korzenia:
// węzeł wewnętrzny z podziałem p x q dzieli blok rows x cols tak, że dziecko child(i, j) zajmuje
// wiersze [i*rows/p, (i+1)*rows/p) i kolumny [j*cols/q, (j+1)*cols/q).
public final class HMatrix {
    // stałe losowego SVD: dodatkowe kolumny próbki, iteracje potęgowe, ziarno (powtarzalne wyniki)
    private static final int OVERSAMPLE = 8;
    private static final int POWER_ITERS = 2;
    private static final long SEED = 12345;
    private static final double SIGMA_TOL = 1e-9;

    // podział bloku na rows x cols dzieci (np. 2x2 = quadtree, 1x2 = tylko kolumny)
    public record Split(int rows, int cols) {
        public Split {
            if (rows < 1 || cols < 1 || rows * cols < 2) throw new IllegalArgumentException("Zły podział " + rows + "x" + cols);
        }

        // "2x2,3x3" -> [2x2, 3x3]
        public static List<Split> parse(String list) {
            var out = new ArrayList<Split>();
            for (var part : list.split(",")) {
                var pq = part.trim().toLowerCase(Locale.ROOT).split("x");
                if (pq.length != 2) throw new IllegalArgumentException("Podział ma postać PxQ, a jest: " + part);
                out.add(new Split(Integer.parseInt(pq[0]), Integer.parseInt(pq[1])));
            }
            return List.copyOf(out);
        }

        public static String format(List<Split> splits) {
            return splits.stream().map(Split::toString).collect(Collectors.joining("+"));
        }

        @Override
        public String toString() { return rows + "x" + cols; }
    }

    // JACOBI: pełne (dokładne) SVD bloku, z którego bierzemy r+1 trójek.
    // RANDOM: losowe obcięte SVD od razu na r+1 trójek (truncatedSVD z wykładu), dużo mniej pamięci i czasu.
    public enum Svd { JACOBI, RANDOM }

    // maxRank = r (b na wykładzie): najwyżej tyle wartości osobliwych w liściu
    // delta: wartości osobliwe < delta wyrzucamy; blok dzielimy, gdy sigma_{r+1} >= delta
    // saveMemory: liść gęsty, gdy blok wprost zajmuje nie więcej niż drzewo albo liść niskiego rzędu
    // splits: podziały do sprawdzenia w każdym węźle. Jeden = stały podział (jak na wykładzie);
    //   kilka = w każdym węźle wybieramy podział według search
    public record Params(int maxRank, double delta, boolean saveMemory, List<Split> splits, Svd svd, Search search) {
        public Params {
            if (maxRank < 1) throw new IllegalArgumentException("maxRank musi być >= 1");
            if (splits.isEmpty()) throw new IllegalArgumentException("Potrzebny co najmniej jeden podział");
            splits = List.copyOf(splits);
        }

        public Params(int maxRank, double delta, boolean saveMemory, List<Split> splits, Svd svd) {
            this(maxRank, delta, saveMemory, splits, svd, Search.EXACT);
        }

        public Params(int maxRank, double delta, boolean saveMemory) {
            this(maxRank, delta, saveMemory, List.of(new Split(2, 2)), Svd.RANDOM);
        }

        // sigma < delta z tolerancją względną: delta to zwykle sigma_k całej macierzy policzone innym SVD
        // (pełny Jacobi), a losowe SVD daje tę samą wartość z błędem ~1e-14. Bez tolerancji
        // dla delta = sigma_1 korzeń wychodził zerowy zamiast rzędu 1.
        boolean below(double sigma) {
            return sigma < delta * (1 - SIGMA_TOL);
        }
    }

    // EXACT: pełne przeszukiwanie z przycinaniem, najmniej liczb w całym poddrzewie; czas rośnie
    //   wykładniczo z głębokością (podziały 1x2 i 2x1 = dwa razy głębsze drzewo).
    // GREEDY: patrzymy jeden poziom w dół: wygrywa podział, którego dzieci po zamianie na liście
    //   (niedopuszczalne liczone jak blok wprost, rows * cols) zajmują najmniej. Tylko ten schodzi głębiej,
    //   a jego gotowe liście używamy ponownie, więc koszt to ok. (liczba podziałów) x koszt stałego podziału.
    public enum Search { EXACT, GREEDY }

    public final int rows, cols;
    public final long svdCalls;  // ile SVD policzyło budowanie (koszt szukania podziału)
    final Params params;         // te same r i delta obowiązują w wynikach działań na drzewach
    final Node root;

    sealed interface Node permits Internal, LowRank, Dense, Zero {}

    // węzeł wewnętrzny: podział i dzieci w jednej płaskiej tablicy split.rows * split.cols, wierszami jak Matrix
    record Internal(Split split, Node[] children) implements Node {
        Node child(int i, int j) { return children[i * split.cols() + j]; }
    }

    // liść niskiego rzędu: blok ≈ U * DV, obie macierze wierszami, w float (połowa pamięci double;
    // dla wartości 0..255 błąd zaokrąglenia ~1e-5 jest dużo mniejszy niż błąd kompresji)
    // u: rows x k (pierwsze k kolumn U z SVD), dv: k x cols (D V^T: wiersze V^T razy sigma)
    // rank k nie jest polem: k = u.length / rows
    record LowRank(float[] u, float[] dv) implements Node {}

    // liść gęsty: wartości bloku wprost, wierszami (tylko w trybie oszczędzania pamięci)
    record Dense(float[] values) implements Node {}

    // liść zerowy: blok z samych zer albo wszystkie wartości osobliwe < delta. Jeden wspólny obiekt.
    enum Zero implements Node { INSTANCE }

    HMatrix(int rows, int cols, Params params, long svdCalls, Node root) {
        this.rows = rows;
        this.cols = cols;
        this.params = params;
        this.svdCalls = svdCalls;
        this.root = root;
    }

    public static HMatrix create(DoubleOps ops, MatrixView<double[]> a, Params params) {
        return create(ops, a, params, null);
    }

    // pool != null: dzieci dużych bloków (>= PARALLEL_MIN_AREA) liczą się równolegle (fork/join jak w Binecie).
    // Wynik jest identyczny jak sekwencyjnie: losowe SVD bierze ziarno z położenia bloku, nie z kolejności.
    public static HMatrix create(DoubleOps ops, MatrixView<double[]> a, Params params, ForkJoinPool pool) {
        var b = new Builder(ops, params, pool);
        var root = new Block(a, 0, 0);
        // już w wątku tej puli (np. kanały jako zadania): liczymy od razu, fork zadziała
        var built = pool == null || ForkJoinTask.getPool() == pool ? b.build(root, Long.MAX_VALUE)
                : pool.invoke(ForkJoinTask.adapt(() -> b.build(root, Long.MAX_VALUE)));
        // build zwraca null tylko po przekroczeniu budżetu, a korzeń ma budżet bez ograniczeń
        Objects.requireNonNull(built, "korzeń bez drzewa");
        return new HMatrix(a.rows(), a.cols(), params, b.svdCalls.sum(), built.node);
    }

    public static HMatrix create(DoubleOps ops, MatrixView<double[]> a, int maxRank, double delta, boolean saveMemory) {
        return create(ops, a, new Params(maxRank, delta, saveMemory));
    }

    // Bloki mniejsze niż 64 x 64 liczymy w jednym wątku: SVD takiego bloku trwa ułamek milisekundy,
    // więc osobne zadanie kosztowałoby więcej, niż daje. Odpowiednik progu leaf przy mnożeniu.
    private static final int PARALLEL_MIN_AREA = 64 * 64;

    // węzeł z liczbą liczb w całym poddrzewie (żeby porównywać podziały bez ponownego przechodzenia drzewa)
    private record Built(Node node, long cost) {}

    private static final Built ZERO = new Built(Zero.INSTANCE, 0);

    // widok bloku razem z jego położeniem w całej macierzy (położenie = ziarno losowego SVD)
    private record Block(MatrixView<double[]> a, int r0, int c0) {
        int rows() { return a.rows(); }
        int cols() { return a.cols(); }

        // dziecko (i, j) przy podziale s
        Block child(Split s, int i, int j) {
            int top = i * rows() / s.rows(), bottom = (i + 1) * rows() / s.rows();
            int left = j * cols() / s.cols(), right = (j + 1) * cols() / s.cols();
            return new Block(a.block(top, left, bottom - top, right - left), r0 + top, c0 + left);
        }

        long seed() {
            return SEED ^ (((long) r0 * 1_000_003 + c0) * 1_000_003 + rows()) * 1_000_003 + cols();
        }
    }

    private static final class Builder {
        final DoubleOps ops;  // liczniki to LongAdder, więc wiele wątków może liczyć naraz
        final Params p;
        final ForkJoinPool pool;
        final LongAdder svdCalls = new LongAdder();

        Builder(DoubleOps ops, Params p, ForkJoinPool pool) {
            this.ops = ops;
            this.p = p;
            this.pool = pool;
        }

        private boolean parallel(Block b) {
            return pool != null && (long) b.rows() * b.cols() >= PARALLEL_MIN_AREA;
        }

        // Najtańsze poddrzewo bloku (widok, bez kopiowania), które zajmuje najwyżej budget liczb,
        // albo null, gdy takiego nie ma. Przycinanie (branch and bound): gdy dzieci kandydata
        // przekroczą budżet, przerywamy go bez liczenia reszty.
        Built build(Block b, long budget) {
            if (budget < 0) return null;
            if (isZero(b.a())) return ZERO;
            Built leaf = tryLeaf(b);
            if (leaf != null) return leaf.cost <= budget ? leaf : null;

            // blok niedopuszczalny: trzeba dzielić. W trybie oszczędzania pamięci podział musi być
            // tańszy od bloku wprost (remis = blok wprost: mniej węzłów)
            long dense = (long) b.rows() * b.cols();
            long limit = p.saveMemory() ? Math.min(budget, dense - 1) : budget;
            Built best = null;
            var splits = effectiveSplits(b.rows(), b.cols());
            if (p.search() == Search.GREEDY && splits.size() > 1) {
                best = greedy(b, splits, limit);
            } else {
                // kandydaci po kolei: każdy następny dostaje mniejszy budżet od najlepszego dotąd
                for (Split s : splits) {
                    Built c = split(b, s, limit, null);
                    if (c != null) {
                        best = c;
                        limit = c.cost - 1;  // następny kandydat musi być ściśle tańszy
                    }
                }
            }
            if (best != null) return best;
            return p.saveMemory() && dense <= budget ? dense(b.a()) : null;
        }

        // ready == null albo ready[i] == null: dziecko budujemy rekurencyjnie;
        // ready[i] != null: gotowe dziecko (liść z podglądu w GREEDY).
        // Sekwencyjnie dziecko dostaje budżet pomniejszony o koszt rodzeństwa i przerywamy po pierwszym
        // przekroczeniu. Równolegle każde dziecko dostaje cały budżet, a sumę sprawdzamy po join:
        // przycinanie słabsze (tylko na górnych poziomach), ale wybrane drzewo to samo.
        private Built split(Block b, Split s, long budget, Built[] ready) {
            int n = s.rows() * s.cols();
            var built = new Built[n];
            if (ready != null) System.arraycopy(ready, 0, built, 0, n);
            if (parallel(b)) {
                var tasks = new ForkJoinTask<?>[n];
                for (int idx = 0; idx < n; idx++) {
                    if (built[idx] != null) continue;
                    final int k = idx;
                    var c = b.child(s, idx / s.cols(), idx % s.cols());
                    tasks[k] = ForkJoinTask.adapt(() -> { built[k] = build(c, budget); }).fork();
                }
                // odwrotnie do fork: ostatnie zadanie leży na wierzchu kolejki tego wątku,
                // więc jeśli nikt go nie ukradł, join policzy je tutaj
                for (int idx = n - 1; idx >= 0; idx--) if (tasks[idx] != null) tasks[idx].join();
            }
            var children = new Node[n];
            long cost = 0;
            for (int idx = 0; idx < n; idx++) {
                var child = built[idx];
                if (child == null && !parallel(b))
                    child = build(b.child(s, idx / s.cols(), idx % s.cols()), budget - cost);
                if (child == null || child.cost > budget - cost) return null;
                cost += child.cost;
                children[idx] = child.node;
            }
            return new Built(new Internal(s, children), cost);
        }

        private Built greedy(Block b, List<Split> splits, long budget) {
            // podgląd: dzieci wszystkich kandydatów jako liście (null = niedopuszczalne); równolegle,
            // gdy blok jest duży, bo to (liczba kandydatów) x (liczba dzieci) niezależnych SVD
            var ready = new Built[splits.size()][];
            var tasks = new ArrayList<ForkJoinTask<?>>();
            for (int q = 0; q < splits.size(); q++) {
                var s = splits.get(q);
                ready[q] = new Built[s.rows() * s.cols()];
                for (int idx = 0; idx < ready[q].length; idx++) {
                    final int qq = q, k = idx;
                    var c = b.child(s, idx / s.cols(), idx % s.cols());
                    Runnable peek = () -> ready[qq][k] = isZero(c.a()) ? ZERO : tryLeaf(c);
                    if (parallel(b)) tasks.add(ForkJoinTask.adapt(peek).fork());
                    else peek.run();
                }
            }
            for (int t = tasks.size() - 1; t >= 0; t--) tasks.get(t).join();

            // wynik kandydata: suma kosztów dzieci, niedopuszczalne dziecko liczone jak blok wprost
            var score = new long[splits.size()];
            for (int q = 0; q < splits.size(); q++) {
                var s = splits.get(q);
                for (int idx = 0; idx < ready[q].length; idx++) {
                    var leaf = ready[q][idx];
                    var c = b.child(s, idx / s.cols(), idx % s.cols());
                    score[q] += leaf != null ? leaf.cost : (long) c.rows() * c.cols();
                }
            }
            // Remis (zwykle: żadne dziecko nie jest jeszcze dopuszczalne, wynik = rows * cols)
            // wygrywa podział z dziećmi bliższymi kwadratu. Bez tego 1x2+2x1 zawsze wybierał 1x2
            // i ciął blok na paski szerokości 1, a takie paski są gęste (64% liczb zamiast 18%).
            int best = 0;
            for (int q = 1; q < splits.size(); q++)
                if (score[q] < score[best]
                        || score[q] == score[best] && aspect(b, splits.get(q)) < aspect(b, splits.get(best)))
                    best = q;
            var chosen = ready[best];
            // liście przegranych idą do śmieci
            Arrays.fill(ready, null);
            return split(b, splits.get(best), budget, chosen);
        }

        // wydłużenie dziecka: dłuższy bok / krótszy (1 = kwadrat)
        private static double aspect(Block b, Split s) {
            double h = (double) b.rows() / s.rows(), w = (double) b.cols() / s.cols();
            return Math.max(h, w) / Math.min(h, w);
        }

        // podziały przycięte do rozmiaru bloku (3x3 na bloku 2x5 to 2x3), bez powtórzeń i bez 1x1
        private List<Split> effectiveSplits(int rows, int cols) {
            var out = new LinkedHashSet<Split>();
            for (Split s : p.splits()) {
                int r = Math.min(s.rows(), rows), c = Math.min(s.cols(), cols);
                if (r * c > 1) out.add(new Split(r, c));
            }
            return List.copyOf(out);
        }

        // Liść, gdy blok jest dopuszczalny (sigma_{r+1} < delta), inaczej null.
        // Osobna metoda: wyniki SVD (u, s, v) przestają być osiągalne, zanim zejdziemy do dzieci,
        // więc w pamięci jest naraz tylko SVD jednego bloku, a nie całej ścieżki od korzenia.
        private Built tryLeaf(Block b) {
            var a = b.a();
            int rows = a.rows(), cols = a.cols(), n = Math.min(rows, cols);
            int r = p.maxRank();
            int t = Math.min(r + 1, n);  // truncatedSVD(A, r+1)
            var u = ops.newMatrix(rows, t);
            var s = ops.newMatrix(1, t);
            var v = ops.newMatrix(cols, t);
            svdCalls.increment();
            if (p.svd() == Svd.RANDOM)
                ops.randomizedSvd(a, u.view(), s.view(), v.view(), OVERSAMPLE, POWER_ITERS, new Random(b.seed()));
            else ops.svd(a, u.view(), s.view(), v.view());

            // warunek dopuszczalności; blok o boku <= r jest zawsze dopuszczalny (sigma_{r+1} = 0)
            if (r < n && !p.below(ops.get(s.view(), 0, r))) return null;
            int k = 0;
            while (k < Math.min(r, n)) {
                double sigma = ops.get(s.view(), 0, k);
                if (sigma <= 0 || p.below(sigma)) break;
                k++;
            }
            if (p.saveMemory() && (long) k * (rows + cols) >= (long) rows * cols) return dense(a);
            if (k == 0) return ZERO;

            // zostawiamy k pierwszych kolumn U i k wierszy D V^T
            var uk = new float[rows * k];
            for (int i = 0; i < rows; i++)
                for (int l = 0; l < k; l++) uk[i * k + l] = (float) ops.get(u.view(), i, l);
            var dv = new float[k * cols];
            for (int l = 0; l < k; l++) {
                double sigma = ops.get(s.view(), 0, l);
                for (int j = 0; j < cols; j++) dv[l * cols + j] = (float) (sigma * ops.get(v.view(), j, l));
            }
            ops.muls.add((long) k * cols);
            return new Built(new LowRank(uk, dv), (long) k * (rows + cols));
        }

        // "if block consist of zeros" z wykładu: tanie sprawdzenie przed SVD (np. czarne tło)
        private boolean isZero(MatrixView<double[]> a) {
            for (int i = 0; i < a.rows(); i++)
                for (int j = 0; j < a.cols(); j++)
                    if (ops.get(a, i, j) != 0) return false;
            return true;
        }

        private Built dense(MatrixView<double[]> a) {
            int rows = a.rows(), cols = a.cols();
            var values = new float[rows * cols];
            for (int i = 0; i < rows; i++)
                for (int j = 0; j < cols; j++) values[i * cols + j] = (float) ops.get(a, i, j);
            return new Built(new Dense(values), values.length);
        }
    }

    // liść razem z położeniem i rozmiarem jego bloku, wyliczonymi po drodze od korzenia
    @FunctionalInterface
    interface LeafVisitor {
        void visit(Node leaf, int r0, int c0, int rows, int cols);
    }

    public void forEachLeaf(LeafVisitor visitor) {
        visit(root, 0, 0, rows, cols, visitor);
    }

    private static void visit(Node node, int r0, int c0, int rows, int cols, LeafVisitor visitor) {
        if (!(node instanceof Internal in)) {
            visitor.visit(node, r0, c0, rows, cols);
            return;
        }
        int p = in.split().rows(), q = in.split().cols();
        for (int i = 0; i < p; i++)
            for (int j = 0; j < q; j++) {
                int top = i * rows / p, bottom = (i + 1) * rows / p;
                int left = j * cols / q, right = (j + 1) * cols / q;
                visit(in.child(i, j), r0 + top, c0 + left, bottom - top, right - left, visitor);
            }
    }

    // odtworzenie całej macierzy: każdy liść zapisuje swój blok w widoku wyniku
    public common.Matrix<double[]> decompress(DoubleOps ops) {
        var out = ops.newMatrix(rows, cols);  // nowa macierz to same zera, więc liść zerowy nic nie robi
        forEachLeaf((leaf, r0, c0, h, w) -> {
            var block = out.view().block(r0, c0, h, w);
            switch (leaf) {
                case LowRank lr -> {
                    int k = lr.u().length / h;
                    ops.multiply(ops.wrap(toDouble(lr.u()), h, k).view(), ops.wrap(toDouble(lr.dv()), k, w).view(), block);
                }
                case Dense d -> ops.copy(ops.wrap(toDouble(d.values()), h, w).view(), block);
                case Zero _, Internal _ -> {}  // Internal nie jest liściem, tu nie trafia
            }
        });
        return out;
    }

    private static double[] toDouble(float[] x) {
        var out = new double[x.length];
        for (int i = 0; i < x.length; i++) out[i] = x[i];
        return out;
    }

    // ile liczb trzymają liście (to, co zastępuje rows * cols liczb oryginału)
    public long numbers() {
        long[] sum = {0};
        forEachLeaf((leaf, _, _, _, _) -> sum[0] += switch (leaf) {
            case LowRank lr -> lr.u().length + lr.dv().length;
            case Dense d -> d.values().length;
            case Zero _, Internal _ -> 0;
        });
        return sum[0];
    }

    // bajty danych liści (float); bez narzutu obiektów Javy, jak przy zapisie do pliku
    public long bytes() {
        return numbers() * Float.BYTES;
    }

    public int leaves() {
        int[] count = {0};
        forEachLeaf((_, _, _, _, _) -> count[0]++);
        return count[0];
    }

    // ile węzłów wewnętrznych użyło każdego podziału, np. "2x2:120 3x3:7"
    public String splitUsage() {
        var counts = new TreeMap<String, Integer>();
        countSplits(root, counts);
        var sb = new StringBuilder();
        counts.forEach((s, c) -> sb.append(sb.isEmpty() ? "" : " ").append(s).append(':').append(c));
        return sb.toString();
    }

    private static void countSplits(Node node, Map<String, Integer> counts) {
        if (!(node instanceof Internal(Split split, Node[] children))) return;
        counts.merge(split.toString(), 1, Integer::sum);
        for (Node c : children) countSplits(c, counts);
    }

    // ramki liści; factors = też paski U (pionowy, szerokość k) i DV (poziomy, wysokość k),
    // liść gęsty zamalowany w całości
    public void draw(Graphics2D g, int scale, boolean factors) {
        forEachLeaf((leaf, r0, c0, h, w) -> {
            int x = c0 * scale, y = r0 * scale;
            if (factors) {
                if (leaf instanceof Dense) g.fillRect(x, y, w * scale, h * scale);
                if (leaf instanceof LowRank lr) {
                    int k = lr.u().length / h;
                    g.fillRect(x, y, k * scale, h * scale);
                    g.fillRect(x, y, w * scale, k * scale);
                }
            }
            g.drawRect(x, y, w * scale, h * scale);
        });
    }
}
