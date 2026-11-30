package compression;

import common.DoubleOps;
import common.MatrixView;

import java.awt.Graphics2D;

// Skompresowana macierz rows x cols: drzewo czwórkowe (quadtree) bloków.
// Węzły nie pamiętają położenia ani rozmiaru swojego bloku. Liczymy je przy schodzeniu od korzenia:
// blok rows x cols dzieli się na SPLIT x SPLIT bloków, dziecko child(i, j) zajmuje
// wiersze [i*rows/SPLIT, (i+1)*rows/SPLIT) i kolumny [j*cols/SPLIT, (j+1)*cols/SPLIT).
public final class HMatrix {
    // podział na 2 x 2 (quadtree); większy podział wymaga bloków o boku >= SPLIT przy dzieleniu
    private static final int SPLIT = 2;

    public final int rows, cols;
    private final Node root;

    sealed interface Node permits Internal, LowRank, Dense, Zero {}

    // węzeł wewnętrzny: tylko dzieci, bez danych. Jedna płaska tablica SPLIT * SPLIT (jeden obiekt zamiast
    // tablicy tablic), wierszami jak Matrix; child(i, j) = blok w i-tym rzędzie i j-tej kolumnie podziału
    record Internal(Node[] children) implements Node {
        Node child(int i, int j) { return children[i * SPLIT + j]; }
    }

    // liść niskiego rzędu: blok ≈ U * DV, obie macierze wierszami w tablicach
    // u: rows x k (pierwsze k kolumn U z SVD), dv: k x cols (D V^T: wiersze V^T razy sigma)
    // rank k nie jest polem: k = u.length / rows
    record LowRank(double[] u, double[] dv) implements Node {}

    // liść gęsty: wartości bloku wprost, wierszami (tylko w trybie oszczędzania pamięci)
    record Dense(double[] values) implements Node {}

    // liść zerowy: wszystkie wartości osobliwe bloku < delta, blok przybliżamy zerami.
    // Jeden wspólny obiekt na całe drzewo, nic nie przechowuje.
    enum Zero implements Node { INSTANCE }

    private HMatrix(int rows, int cols, Node root) {
        this.rows = rows;
        this.cols = cols;
        this.root = root;
    }

    // maxRank = r (b na wykładzie): najwyżej tyle wartości osobliwych w liściu
    // delta: wartości osobliwe < delta wyrzucamy; blok dzielimy, gdy sigma_{r+1} >= delta
    // saveMemory: liść gęsty, gdy u i dv miałyby więcej liczb niż sam blok
    public static HMatrix create(DoubleOps ops, MatrixView<double[]> a, int maxRank, double delta, boolean saveMemory) {
        if (maxRank < 1) throw new IllegalArgumentException("maxRank musi być >= 1");
        return new HMatrix(a.rows(), a.cols(), build(ops, a, maxRank, delta, saveMemory));
    }

    // a to widok na blok macierzy wejściowej (bez kopiowania)
    private static Node build(DoubleOps ops, MatrixView<double[]> a, int maxRank, double delta, boolean saveMemory) {
        int rows = a.rows(), cols = a.cols(), n = Math.min(rows, cols);
        var u = ops.newMatrix(rows, n);
        var s = ops.newMatrix(1, n);
        var v = ops.newMatrix(cols, n);
        ops.svd(a, u.view(), s.view(), v.view());

        // warunek dopuszczalności; blok o boku <= r jest zawsze dopuszczalny (sigma_{r+1} = 0)
        if (maxRank >= n || ops.get(s.view(), 0, maxRank) < delta) {
            int k = 0;
            while (k < Math.min(maxRank, n)) {
                double sigma = ops.get(s.view(), 0, k);
                if (sigma <= 0 || sigma < delta) break;
                k++;
            }
            if (saveMemory && !lowRankCheaper(k, rows, cols)) return dense(ops, a);
            if (k == 0) return Zero.INSTANCE;

            // zostawiamy k pierwszych kolumn U i k wierszy D V^T; reszta wyników SVD idzie do śmieci
            var uk = new double[rows * k];
            ops.copy(u.view().block(0, 0, rows, k), ops.wrap(uk, rows, k).view());
            var dv = new double[k * cols];
            for (int l = 0; l < k; l++)
                for (int j = 0; j < cols; j++)
                    dv[l * cols + j] = ops.get(s.view(), 0, l) * ops.get(v.view(), j, l);
            ops.muls.add((long) k * cols);
            return new LowRank(uk, dv);
        }
        // nawet rank r nie dałby mniej liczb niż blok wprost, więc nie ma po co dzielić dalej
        // ponytail: heurystyka, dzieci z rankiem 0 mogłyby wyjść taniej; sprawdzać, jeśli bloki zerowe są częste
        if (saveMemory && !lowRankCheaper(maxRank, rows, cols)) return dense(ops, a);

        var children = new Node[SPLIT * SPLIT];
        for (int i = 0; i < SPLIT; i++)
            for (int j = 0; j < SPLIT; j++) {
                int r0 = i * rows / SPLIT, r1 = (i + 1) * rows / SPLIT;
                int c0 = j * cols / SPLIT, c1 = (j + 1) * cols / SPLIT;
                children[i * SPLIT + j] = build(ops, a.block(r0, c0, r1 - r0, c1 - c0), maxRank, delta, saveMemory);
            }
        return new Internal(children);
    }

    // liczby w u i dv: k * (rows + cols), blok wprost: rows * cols (wykład: 2rn kontra n^2)
    private static boolean lowRankCheaper(int k, int rows, int cols) {
        return (long) k * (rows + cols) < (long) rows * cols;
    }

    private static Dense dense(DoubleOps ops, MatrixView<double[]> a) {
        var values = new double[a.rows() * a.cols()];
        ops.copy(a, ops.wrap(values, a.rows(), a.cols()).view());
        return new Dense(values);
    }

    // liść razem z położeniem i rozmiarem jego bloku, wyliczonymi po drodze od korzenia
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
        for (int i = 0; i < SPLIT; i++)
            for (int j = 0; j < SPLIT; j++) {
                int top = i * rows / SPLIT, bottom = (i + 1) * rows / SPLIT;
                int left = j * cols / SPLIT, right = (j + 1) * cols / SPLIT;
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
                    ops.multiply(ops.wrap(lr.u(), h, k).view(), ops.wrap(lr.dv(), k, w).view(), block);
                }
                case Dense d -> ops.copy(ops.wrap(d.values(), h, w).view(), block);
                default -> {}
            }
        });
        return out;
    }

    // ile liczb trzymają liście (to, co zastępuje rows * cols liczb oryginału)
    public long numbers() {
        long[] sum = {0};
        forEachLeaf((leaf, r0, c0, h, w) -> sum[0] += switch (leaf) {
            case LowRank lr -> lr.u().length + lr.dv().length;
            case Dense d -> d.values().length;
            default -> 0;
        });
        return sum[0];
    }

    public int leaves() {
        int[] count = {0};
        forEachLeaf((leaf, r0, c0, h, w) -> count[0]++);
        return count[0];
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
