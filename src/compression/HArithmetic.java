package compression;

import common.DoubleOps;
import common.Matrix;
import compression.HMatrix.Dense;
import compression.HMatrix.Internal;
import compression.HMatrix.LowRank;
import compression.HMatrix.Node;
import compression.HMatrix.Params;
import compression.HMatrix.Split;
import compression.HMatrix.Zero;

import java.util.Arrays;

// Działania na skompresowanych macierzach bez dekompresji: H * x, A + B, A * B (wykład 2).
// Wynik A + B i A * B to znów drzewo z tym samym warunkiem dopuszczalności (r, delta) co w kompresji.
// Niezmiennik liści: ||U||_2 <= 1 (kolumny ortonormalne albo fragment takich kolumn), więc
// ||blok|| <= ||DV||. Dzięki temu pusty blok poznajemy bez SVD (metoda leaf).
public final class HArithmetic {
    private final DoubleOps ops;
    private final Params p;
    private final Split split;

    private HArithmetic(DoubleOps ops, Params p) {
        if (p.splits().size() != 1)
            throw new IllegalArgumentException("Działania na drzewach wymagają stałego podziału");
        this.ops = ops;
        this.p = p;
        this.split = p.splits().getFirst();
        if (split.rows() != split.cols())
            throw new IllegalArgumentException("Działania na drzewach wymagają podziału p x p");
    }

    // ---------------------------------------------------------------- H * x

    public static double[] multiply(HMatrix h, double[] x) {
        if (x.length != h.cols) throw new IllegalArgumentException("Niezgodne wymiary macierzy");
        var y = new double[h.rows];
        multiplyAdd(h.root, x, 0, y, 0, h.rows, h.cols);
        return y;
    }

    // y[y0..] += blok * x[x0..]; na wykładzie wyniki dzieci się dodaje, tu od razu trafiają do y
    private static void multiplyAdd(Node node, double[] x, int x0, double[] y, int y0, int rows, int cols) {
        switch (node) {
            case Zero _ -> {}
            case LowRank(float[] u, float[] dv) -> {
                int k = u.length / rows;
                for (int l = 0; l < k; l++) {
                    double s = 0;
                    for (int j = 0; j < cols; j++) s += dv[l * cols + j] * x[x0 + j];
                    for (int i = 0; i < rows; i++) y[y0 + i] += u[i * k + l] * s;
                }
            }
            case Dense(float[] a) -> {
                for (int i = 0; i < rows; i++) {
                    double s = 0;
                    for (int j = 0; j < cols; j++) s += a[i * cols + j] * x[x0 + j];
                    y[y0 + i] += s;
                }
            }
            case Internal in -> {
                int q = in.split().rows(), t = in.split().cols();
                for (int i = 0; i < q; i++)
                    for (int j = 0; j < t; j++) {
                        int top = i * rows / q, left = j * cols / t;
                        multiplyAdd(in.child(i, j), x, x0 + left, y, y0 + top,
                                (i + 1) * rows / q - top, (j + 1) * cols / t - left);
                    }
            }
        }
    }

    // ---------------------------------------------------------------- A + B, A * B

    public static HMatrix add(DoubleOps ops, HMatrix a, HMatrix b) {
        if (a.rows != b.rows || a.cols != b.cols) throw new IllegalArgumentException("Niezgodne wymiary macierzy");
        var h = new HArithmetic(ops, a.params);
        return new HMatrix(a.rows, a.cols, a.params, 0, h.compact(h.add(a.root, b.root, a.rows, a.cols), a.rows, a.cols));
    }

    public static HMatrix multiply(DoubleOps ops, HMatrix a, HMatrix b) {
        if (a.cols != b.rows) throw new IllegalArgumentException("Niezgodne wymiary macierzy");
        var h = new HArithmetic(ops, a.params);
        return new HMatrix(a.rows, b.cols, a.params, 0,
                h.compact(h.multiply(a.root, b.root, a.rows, a.cols, b.cols), a.rows, b.cols));
    }

    private Node add(Node a, Node b, int rows, int cols) {
        if (a instanceof Zero) return b;
        if (b instanceof Zero) return a;
        if (!(a instanceof Internal) && !(b instanceof Internal)
                && (a instanceof Dense || b instanceof Dense)) {
            // mem=1: dodajemy wartości wprost, bez SVD. Rząd sumy sprawdza raz, na końcu, compact.
            var sum = values(a, rows, cols).clone();
            var y = values(b, rows, cols);
            for (int i = 0; i < sum.length; i++) sum[i] += y[i];
            ops.adds.add(sum.length);
            return new Dense(sum);
        }
        if (!(a instanceof Internal) && !(b instanceof Internal))
            return recompress(concat(factors(a, rows, cols), factors(b, rows, cols), rows, cols), rows, cols);
        // co najmniej jeden węzeł wewnętrzny: drugi (jeśli to liść) tniemy tak samo
        Internal x = divide(a, rows, cols), y = divide(b, rows, cols);
        var children = new Node[x.children().length];
        for (int i = 0; i < x.split().rows(); i++)
            for (int j = 0; j < x.split().cols(); j++)
                children[i * x.split().cols() + j] = add(x.child(i, j), y.child(i, j),
                        size(rows, x.split().rows(), i), size(cols, x.split().cols(), j));
        return join(x.split(), children);
    }

    // a: rows x mid, b: mid x cols
    private Node multiply(Node a, Node b, int rows, int mid, int cols) {
        if (a instanceof Zero || b instanceof Zero) return Zero.INSTANCE;
        if (a instanceof Dense(float[] x) && b instanceof Dense(float[] y)) {
            var c = product(x, y, rows, mid, cols);
            return negligible(squares(c)) ? Zero.INSTANCE : new Dense(c);
        }
        if (!(a instanceof Internal) && !(b instanceof Internal)) {
            // (U1 V1)(U2 V2) = U1 ((V1 U2) V2): rząd nie rośnie, SVD niepotrzebne
            LowRank x = factors(a, rows, mid), y = factors(b, mid, cols);
            int k = x.u().length / rows, l = y.u().length / mid;
            return leaf(x.u(), product(product(x.dv(), y.u(), k, mid, l), y.dv(), k, l, cols), rows, cols);
        }
        Internal x = divide(a, rows, mid), y = divide(b, mid, cols);
        var s = new Split(x.split().rows(), y.split().cols());
        var children = new Node[s.rows() * s.cols()];
        for (int i = 0; i < s.rows(); i++)
            for (int j = 0; j < s.cols(); j++) {
                int h = size(rows, s.rows(), i), w = size(cols, s.cols(), j);
                Node sum = Zero.INSTANCE;
                for (int k = 0; k < x.split().cols(); k++)
                    sum = add(sum, multiply(x.child(i, k), y.child(k, j), h, size(mid, x.split().cols(), k), w), h, w);
                children[i * s.cols() + j] = sum;
            }
        return join(s, children);
    }

    // rSVDofCompressed z wykładu: blok U * DV rzędu najwyżej k1 + k2 sprowadzamy do liścia rzędu <= r.
    // Samo obcięcie do r wyrzuciłoby wartości osobliwe >= delta, więc gdy sigma_{r+1} >= delta,
    // dzielimy blok tak jak w kompresji.
    private Node recompress(LowRank x, int rows, int cols) {
        int k = x.u().length / rows;
        if (rows == 1 && cols == 1) {  // "v, w to liczby"
            double sum = 0;
            for (int l = 0; l < k; l++) sum += (double) x.u()[l] * x.dv()[l];
            ops.muls.add(k);
            ops.adds.add(k - 1);
            return leaf(new float[]{1}, new float[]{(float) sum}, 1, 1);
        }
        // U = U1 S1 W1^T, potem (S1 W1^T) DV = U2 S2 V2^T, razem (U1 U2) S2 V2^T. Dwa małe SVD zamiast SVD bloku.
        int t1 = Math.min(rows, k), t = Math.min(t1, cols);
        var u1 = ops.newMatrix(rows, t1);
        var s1 = ops.newMatrix(1, t1);
        var w1 = ops.newMatrix(k, t1);
        ops.svd(wrap(x.u(), rows, k).view(), u1.view(), s1.view(), w1.view());
        var sw = ops.newMatrix(t1, k);
        for (int i = 0; i < t1; i++)
            for (int l = 0; l < k; l++) ops.set(sw.view(), i, l, ops.get(s1.view(), 0, i) * ops.get(w1.view(), l, i));
        var b = ops.newMatrix(t1, cols);
        ops.multiply(sw.view(), wrap(x.dv(), k, cols).view(), b.view());
        var u2 = ops.newMatrix(t1, t);
        var s2 = ops.newMatrix(1, t);
        var v2 = ops.newMatrix(cols, t);
        ops.svd(b.view(), u2.view(), s2.view(), v2.view());

        int rank = 0;
        while (rank < t && ops.get(s2.view(), 0, rank) > 0 && !p.below(ops.get(s2.view(), 0, rank))) rank++;
        if (rank == 0) return Zero.INSTANCE;
        if (rank > p.maxRank()) {  // blok niedopuszczalny
            Internal in = divide(x, rows, cols);
            var children = in.children();
            for (int i = 0; i < in.split().rows(); i++)
                for (int j = 0; j < in.split().cols(); j++) {
                    int idx = i * in.split().cols() + j;
                    int h = size(rows, in.split().rows(), i), w = size(cols, in.split().cols(), j);
                    if (!(children[idx] instanceof Zero))
                        children[idx] = recompress(factors(children[idx], h, w), h, w);
                }
            return join(in.split(), children);
        }
        var u = new float[rows * rank];
        for (int i = 0; i < rows; i++)
            for (int l = 0; l < rank; l++) {
                double sum = 0;
                for (int q = 0; q < t1; q++) sum += ops.get(u1.view(), i, q) * ops.get(u2.view(), q, l);
                u[i * rank + l] = (float) sum;
            }
        var dv = new float[rank * cols];
        for (int l = 0; l < rank; l++)
            for (int j = 0; j < cols; j++) dv[l * cols + j] = (float) (ops.get(s2.view(), 0, l) * ops.get(v2.view(), j, l));
        ops.muls.add((long) t1 * k + (long) rows * rank * t1 + (long) rank * cols);
        ops.adds.add((long) rows * rank * (t1 - 1));
        return new LowRank(u, dv);
    }

    // mem=1: gotowe drzewo przepisujemy według reguły z kompresji. Liść gęsty mógł powstać z sumy, więc jego rząd
    // sprawdzamy dopiero tutaj, kompresją z zadania 3. Po tym kroku każde dziecko zajmuje najwyżej tyle, co jego blok,
    // więc podział nie jest tańszy od bloku wprost tylko wtedy, gdy wszystkie dzieci są gęste: wtedy je scalamy.
    private Node compact(Node node, int rows, int cols) {
        if (!p.saveMemory()) return node;
        if (node instanceof Dense(float[] a)) {
            if (negligible(squares(a))) return Zero.INSTANCE;
            return a.length == 1 ? node : HMatrix.create(ops, wrap(a, rows, cols).view(), p).root;
        }
        if (node instanceof LowRank(float[] u, float[] dv))
            return u.length + dv.length < rows * cols ? node : new Dense(values(node, rows, cols));
        if (!(node instanceof Internal in)) return node;
        Split s = in.split();
        var children = new Node[in.children().length];
        boolean dense = true;
        for (int i = 0; i < s.rows(); i++)
            for (int j = 0; j < s.cols(); j++) {
                var child = compact(in.child(i, j), size(rows, s.rows(), i), size(cols, s.cols(), j));
                children[i * s.cols() + j] = child;
                dense &= child instanceof Dense;
            }
        if (!dense) return new Internal(s, children);
        var out = new float[rows * cols];
        for (int i = 0; i < s.rows(); i++)
            for (int j = 0; j < s.cols(); j++) {
                var block = ((Dense) children[i * s.cols() + j]).values();
                int top = i * rows / s.rows(), left = j * cols / s.cols(), w = size(cols, s.cols(), j);
                for (int l = 0; l < size(rows, s.rows(), i); l++)
                    System.arraycopy(block, l * w, out, (top + l) * cols + left, w);
            }
        return new Dense(out);
    }

    // ---------------------------------------------------------------- pomocnicze

    // węzeł wewnętrzny bez zmian; liść U * DV tniemy: U na wiersze, DV na kolumny
    private Internal divide(Node node, int rows, int cols) {
        if (node instanceof Internal in) return in;
        var x = factors(node, rows, cols);
        int k = x.u().length / rows;
        var s = new Split(Math.min(split.rows(), rows), Math.min(split.cols(), cols));
        var children = new Node[s.rows() * s.cols()];
        for (int i = 0; i < s.rows(); i++)
            for (int j = 0; j < s.cols(); j++) {
                int top = i * rows / s.rows(), left = j * cols / s.cols(), w = size(cols, s.cols(), j);
                var u = Arrays.copyOfRange(x.u(), top * k, (i + 1) * rows / s.rows() * k);
                var dv = new float[k * w];
                for (int l = 0; l < k; l++) System.arraycopy(x.dv(), l * cols + left, dv, l * w, w);
                children[i * s.cols() + j] = leaf(u, dv, size(rows, s.rows(), i), w);
            }
        return new Internal(s, children);
    }

    // liść zerowy, gdy ||U||_F * ||DV||_F < delta: to ograniczenie górne normy bloku, więc każda sigma < delta.
    // Bez tego duży liść z jednym niezerowym elementem po pocięciu dawałby cztery liście zamiast jednego.
    // mem=1: liść gęsty, gdy czynniki zajmują nie mniej niż blok.
    private Node leaf(float[] u, float[] dv, int rows, int cols) {
        ops.muls.add(u.length + dv.length);
        ops.adds.add(u.length + dv.length);
        if (negligible(squares(u) * squares(dv))) return Zero.INSTANCE;
        var leaf = new LowRank(u, dv);
        return p.saveMemory() && u.length + dv.length >= rows * cols ? new Dense(values(leaf, rows, cols)) : leaf;
    }

    // blok o normie Frobeniusa najwyżej sqrt(squaredNorm) ma wszystkie wartości osobliwe < delta
    private boolean negligible(double squaredNorm) {
        return squaredNorm == 0 || p.below(Math.sqrt(squaredNorm));
    }

    private static double squares(float[] x) {
        double sum = 0;
        for (float v : x) sum += (double) v * v;
        return sum;
    }

    private static Node join(Split s, Node[] children) {
        for (Node c : children) if (!(c instanceof Zero)) return new Internal(s, children);
        return Zero.INSTANCE;
    }

    // liść gęsty (mem=1) jako I * A, żeby działania znały tylko jeden rodzaj niezerowego liścia
    private static LowRank factors(Node leaf, int rows, int cols) {
        return switch (leaf) {
            case LowRank lr -> lr;
            case Dense(float[] a) -> {
                var id = new float[rows * rows];
                for (int i = 0; i < rows; i++) id[i * rows + i] = 1;
                yield new LowRank(id, a);
            }
            case Zero _, Internal _ -> throw new IllegalStateException("to nie jest niezerowy liść");
        };
    }

    // wartości niezerowego liścia wprost, wierszami
    private float[] values(Node leaf, int rows, int cols) {
        if (leaf instanceof Dense(float[] a)) return a;
        var x = (LowRank) leaf;
        return product(x.u(), x.dv(), rows, x.u().length / rows, cols);
    }

    // [U1 U2], [DV1; DV2]: suma dwóch liści zapisana jako jeden liść rzędu k1 + k2
    private static LowRank concat(LowRank a, LowRank b, int rows, int cols) {
        int ka = a.u().length / rows, kb = b.u().length / rows, k = ka + kb;
        var u = new float[rows * k];
        for (int i = 0; i < rows; i++) {
            System.arraycopy(a.u(), i * ka, u, i * k, ka);
            System.arraycopy(b.u(), i * kb, u, i * k + ka, kb);
        }
        var dv = Arrays.copyOf(a.dv(), k * cols);
        System.arraycopy(b.dv(), 0, dv, ka * cols, kb * cols);
        return new LowRank(u, dv);
    }

    // a (rows x mid) * b (mid x cols)
    private float[] product(float[] a, float[] b, int rows, int mid, int cols) {
        var c = new float[rows * cols];
        for (int i = 0; i < rows; i++)
            for (int j = 0; j < cols; j++) {
                double sum = 0;
                for (int k = 0; k < mid; k++) sum += (double) a[i * mid + k] * b[k * cols + j];
                c[i * cols + j] = (float) sum;
            }
        ops.muls.add((long) rows * mid * cols);
        ops.adds.add((long) rows * (mid - 1) * cols);
        return c;
    }

    private Matrix<double[]> wrap(float[] x, int rows, int cols) {
        var d = new double[x.length];
        for (int i = 0; i < x.length; i++) d[i] = x[i];
        return ops.wrap(d, rows, cols);
    }

    // długość i-tej z n części odcinka len (jak w HMatrix)
    private static int size(int len, int n, int i) {
        return (i + 1) * len / n - i * len / n;
    }
}
