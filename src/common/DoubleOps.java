package common;

import java.util.Arrays;
import java.util.Random;

public final class DoubleOps extends MatrixOps<double[]> {

    public double get(MatrixView<double[]> v, int i, int j) { return v.data[v.checkedIdx(i, j)]; }
    public void set(MatrixView<double[]> v, int i, int j, double value) { v.data[v.checkedIdx(i, j)] = value; }

    // macierz na istniejącej tablicy (bez kopiowania), dane wierszami
    public Matrix<double[]> wrap(double[] data, int rows, int cols) {
        if (data.length != rows * cols)
            throw new IllegalArgumentException("Tablica nie pasuje do wymiarów " + rows + "x" + cols);
        return new Matrix<>(data, rows, cols);
    }

    public Matrix<double[]> random(int rows, int cols, double min, double max, Random rnd) {
        Matrix<double[]> m = newMatrix(rows, cols);
        MatrixView<double[]> v = m.view();
        for (int i = 0; i < rows; i++)
            for (int j = 0; j < cols; j++)
                set(v, i, j, min + rnd.nextDouble() * (max - min));
        return m;
    }

    @Override
    protected double[] alloc(int n) { return new double[n]; }

    @Override
    protected void zeroImpl(MatrixView<double[]> c) {
        for (int i = 0; i < c.rows; i++) {
            int from = c.idx(i, 0);
            Arrays.fill(c.data, from, from + c.cols, 0.0);
        }
    }

    @Override
    protected void addImpl(MatrixView<double[]> a, MatrixView<double[]> b, MatrixView<double[]> c) {
        for (int i = 0; i < a.rows; i++)
            for (int j = 0; j < a.cols; j++)
                c.data[c.idx(i, j)] = a.data[a.idx(i, j)] + b.data[b.idx(i, j)];
    }

    @Override
    protected void subtractImpl(MatrixView<double[]> a, MatrixView<double[]> b, MatrixView<double[]> c) {
        for (int i = 0; i < a.rows; i++)
            for (int j = 0; j < a.cols; j++)
                c.data[c.idx(i, j)] = a.data[a.idx(i, j)] - b.data[b.idx(i, j)];
    }

    @Override
    protected void negateImpl(MatrixView<double[]> a, MatrixView<double[]> c) {
        for (int i = 0; i < a.rows; i++)
            for (int j = 0; j < a.cols; j++)
                c.data[c.idx(i, j)] = -a.data[a.idx(i, j)];
    }

    // Gauss-Jordan z częściowym wyborem elementu głównego; c startuje jako I
    @Override
    protected void invertImpl(MatrixView<double[]> a, MatrixView<double[]> c) {
        int n = a.rows;
        double[] w = new double[n * n];
        for (int i = 0; i < n; i++)
            System.arraycopy(a.data, a.idx(i, 0), w, i * n, n);
        zeroImpl(c);
        for (int i = 0; i < n; i++)
            c.data[c.idx(i, i)] = 1.0;

        for (int p = 0; p < n; p++) {
            int best = p;
            for (int r = p + 1; r < n; r++)
                if (Math.abs(w[r * n + p]) > Math.abs(w[best * n + p])) best = r;
            if (w[best * n + p] == 0.0)
                throw new ArithmeticException("Macierz osobliwa");
            if (best != p) {
                for (int j = 0; j < n; j++) {
                    double t = w[p * n + j]; w[p * n + j] = w[best * n + j]; w[best * n + j] = t;
                    int ip = c.idx(p, j), ib = c.idx(best, j);
                    t = c.data[ip]; c.data[ip] = c.data[ib]; c.data[ib] = t;
                }
            }
            double inv = 1.0 / w[p * n + p];
            for (int j = 0; j < n; j++) {
                w[p * n + j] *= inv;
                c.data[c.idx(p, j)] *= inv;
            }
            for (int r = 0; r < n; r++) {
                double f = w[r * n + p];
                if (r == p || f == 0.0) continue;
                for (int j = 0; j < n; j++) {
                    w[r * n + j] -= f * w[p * n + j];
                    c.data[c.idx(r, j)] -= f * c.data[c.idx(p, j)];
                }
            }
        }
    }

    @Override
    protected void copyImpl(MatrixView<double[]> a, MatrixView<double[]> c) {
        for (int i = 0; i < a.rows; i++)
            System.arraycopy(a.data, a.idx(i, 0), c.data, c.idx(i, 0), a.cols);
    }

    @Override
    protected void luInPlaceImpl(MatrixView<double[]> a) {
        int n = a.rows;
        for (int k = 0; k < n; k++) {
            int top = a.idx(k, 0);
            double p = a.data[top + k];
            if (p == 0.0)
                throw new ArithmeticException("Zerowy element główny (brak pivotowania)");
            for (int i = k + 1; i < n; i++) {
                int row = a.idx(i, 0);
                double f = a.data[row + k] / p;
                a.data[row + k] = f;
                for (int j = k + 1; j < n; j++)
                    a.data[row + j] -= f * a.data[top + j];
            }
        }
    }

    @Override
    protected void solveUnitLowerImpl(MatrixView<double[]> l, MatrixView<double[]> b) {
        for (int i = 1; i < l.rows; i++)
            for (int k = 0; k < i; k++) {
                double f = l.data[l.idx(i, k)];
                int bi = b.idx(i, 0), bk = b.idx(k, 0);
                for (int j = 0; j < b.cols; j++)
                    b.data[bi + j] -= f * b.data[bk + j];
            }
    }

    @Override
    protected void solveUpperRightImpl(MatrixView<double[]> u, MatrixView<double[]> b) {
        int n = u.rows;
        for (int r = 0; r < b.rows; r++) {
            int base = b.idx(r, 0);
            for (int j = 0; j < n; j++) {
                double s = b.data[base + j];
                for (int k = 0; k < j; k++)
                    s -= b.data[base + k] * u.data[u.idx(k, j)];
                b.data[base + j] = s / u.data[u.idx(j, j)];
            }
        }
    }

    private static final double SVD_EPS = 1e-12;
    private static final int SVD_MAX_SWEEPS = 60;

    // Jednostronna metoda Jacobiego (Hestenesa). Obracamy pary kolumn, aż wszystkie są do siebie
    // prostopadłe: wtedy normy kolumn to wartości osobliwe, znormalizowane kolumny to U,
    // a złożenie wszystkich obrotów to V. Dla szerokiej a liczymy SVD a^T i zamieniamy U z V.
    @Override
    protected SvdWork svdImpl(MatrixView<double[]> a, MatrixView<double[]> u, MatrixView<double[]> s, MatrixView<double[]> v) {
        boolean tall = a.rows >= a.cols;
        int n = Math.min(a.rows, a.cols), m = Math.max(a.rows, a.cols);
        double[][] w = new double[n][m];  // kopia robocza: n kolumn a (albo a^T), każda w osobnej tablicy
        for (int i = 0; i < a.rows; i++)
            for (int j = 0; j < a.cols; j++) {
                double x = a.data[a.idx(i, j)];
                if (tall) w[j][i] = x;
                else w[i][j] = x;
            }
        double[][] q = new double[n][n];  // złożone obroty, startuje jako I
        for (int k = 0; k < n; k++) q[k][k] = 1;

        int sweeps = 0;
        long rotations = 0;
        boolean rotated = true;
        while (rotated && sweeps < SVD_MAX_SWEEPS) {
            rotated = false;
            sweeps++;
            for (int p = 0; p < n - 1; p++)
                for (int k = p + 1; k < n; k++) {
                    double alpha = dot(w[p], w[p]), beta = dot(w[k], w[k]), gamma = dot(w[p], w[k]);
                    if (Math.abs(gamma) <= SVD_EPS * Math.sqrt(alpha * beta)) continue;
                    rotated = true;
                    rotations++;
                    // kąt obrotu, który zeruje iloczyn skalarny kolumn p i k
                    double zeta = (beta - alpha) / (2 * gamma);
                    double t = (zeta >= 0 ? 1 : -1) / (Math.abs(zeta) + Math.sqrt(1 + zeta * zeta));
                    double c = 1 / Math.sqrt(1 + t * t), sn = c * t;
                    rotate(w[p], w[k], c, sn);
                    rotate(q[p], q[k], c, sn);
                }
        }

        double[] norm = new double[n];
        Integer[] order = new Integer[n];
        for (int k = 0; k < n; k++) {
            norm[k] = Math.sqrt(dot(w[k], w[k]));
            order[k] = k;
        }
        Arrays.sort(order, (x, y) -> Double.compare(norm[y], norm[x]));
        for (int k = 0; k < s.cols; k++) {  // obcięte SVD: tylko s.cols największych
            int o = order[k];
            s.data[s.idx(0, k)] = norm[o];
            double inv = norm[o] > 0 ? 1 / norm[o] : 0;
            // a^T = W S Q^T  =>  a = Q S W^T
            double[] left = tall ? w[o] : q[o], right = tall ? q[o] : w[o];
            double leftScale = tall ? inv : 1, rightScale = tall ? 1 : inv;
            for (int i = 0; i < a.rows; i++) u.data[u.idx(i, k)] = left[i] * leftScale;
            for (int j = 0; j < a.cols; j++) v.data[v.idx(j, k)] = right[j] * rightScale;
        }
        return new SvdWork(sweeps, rotations);
    }

    // Losowe obcięte SVD (Halko, Martinsson, Tropp 2011): t = s.cols największych trójek osobliwych a.
    //   1. Y = A * Omega, Omega losowa n x l (l = t + oversample): kolumny Y leżą prawie w obrazie
    //      t największych kierunków A. Q = ortonormalna baza Y (m x l).
    //   2. powerIters razy Q = orth(A * orth(A^T * Q)): mnożenie przez A A^T podnosi sigma do kwadratu,
    //      więc małe wartości osobliwe słabną i baza jest dokładniejsza.
    //   3. B = Q^T A (l x n), pełne SVD małej B Jacobim: B = U_B S V^T, a stąd A ≈ (Q U_B) S V^T.
    // Pamięć O((m + n) * l) zamiast O(m * n), czas O(m * n * l) zamiast O(m * n * min(m, n)).
    // Gdy l nie jest dużo mniejsze od min(m, n), losowanie nic nie daje: liczymy dokładnie Jacobim.
    public void randomizedSvd(MatrixView<double[]> a, MatrixView<double[]> u, MatrixView<double[]> s, MatrixView<double[]> v,
                              int oversample, int powerIters, Random rnd) {
        int m = a.rows, n = a.cols, t = s.cols, l = Math.min(t + oversample, Math.min(m, n));
        if (2 * l > Math.min(m, n)) {
            svd(a, u, s, v);
            return;
        }
        if (u.rows != m || u.cols != t || s.rows != 1 || v.rows != n || v.cols != t)
            throw new IllegalArgumentException("Niezgodne wymiary macierzy");

        double[] omega = new double[n * l];
        for (int i = 0; i < omega.length; i++) omega[i] = rnd.nextGaussian();
        double[] q = new double[m * l];
        multiplyA(a, omega, l, q);
        orthonormalize(q, m, l);
        double[] z = new double[n * l];
        for (int it = 0; it < powerIters; it++) {
            multiplyAt(a, q, l, z);
            orthonormalize(z, n, l);
            multiplyA(a, z, l, q);
            orthonormalize(q, m, l);
        }

        // B^T = A^T Q (n x l) w miejscu z (z ma dokładnie n x l, a po pętli nie jest potrzebne)
        multiplyAt(a, q, l, z);
        // SVD B^T = V S U_B^T: Jacobi dla wysokiej B^T działa na l kolumnach długości n
        var vb = newMatrix(n, l).view();
        var sb = newMatrix(1, l).view();
        var ub = newMatrix(l, l).view();
        svd(wrap(z, n, l).view(), vb, sb, ub);

        // U = Q * U_B (tylko t kolumn), s i V = pierwsze t
        for (int i = 0; i < m; i++)
            for (int c = 0; c < t; c++) {
                double sum = 0;
                for (int r = 0; r < l; r++) sum += q[i * l + r] * ub.data[r * l + c];
                u.data[u.idx(i, c)] = sum;
            }
        muls.add((long) m * l * t);
        adds.add((long) m * (l - 1) * t);
        for (int c = 0; c < t; c++) {
            s.data[s.idx(0, c)] = sb.data[c];
            for (int j = 0; j < n; j++) v.data[v.idx(j, c)] = vb.data[j * l + c];
        }
    }

    // out (a.rows x l) = a * x, x: a.cols x l, wierszami
    private void multiplyA(MatrixView<double[]> a, double[] x, int l, double[] out) {
        Arrays.fill(out, 0.0);
        for (int i = 0; i < a.rows; i++)
            for (int p = 0; p < a.cols; p++) {
                double aip = a.data[a.idx(i, p)];
                for (int c = 0; c < l; c++) out[i * l + c] += aip * x[p * l + c];
            }
        long ops = (long) a.rows * a.cols * l;
        muls.add(ops);
        adds.add(ops);
    }

    // out (a.cols x l) = a^T * x, x: a.rows x l, wierszami
    private void multiplyAt(MatrixView<double[]> a, double[] x, int l, double[] out) {
        Arrays.fill(out, 0, a.cols * l, 0.0);
        for (int i = 0; i < a.rows; i++)
            for (int p = 0; p < a.cols; p++) {
                double aip = a.data[a.idx(i, p)];
                for (int c = 0; c < l; c++) out[p * l + c] += aip * x[i * l + c];
            }
        long ops = (long) a.rows * a.cols * l;
        muls.add(ops);
        adds.add(ops);
    }

    // zmodyfikowany Gram-Schmidt na kolumnach x (rows x cols, wierszami), dwa przebiegi dla stabilności.
    // Kolumna zależna od poprzednich (zostało < 1e-10 jej normy) staje się zerowa.
    private void orthonormalize(double[] x, int rows, int cols) {
        for (int c = 0; c < cols; c++) {
            double before = 0;
            for (int i = 0; i < rows; i++) before += x[i * cols + c] * x[i * cols + c];
            for (int pass = 0; pass < 2; pass++)
                for (int p = 0; p < c; p++) {
                    double d = 0;
                    for (int i = 0; i < rows; i++) d += x[i * cols + p] * x[i * cols + c];
                    for (int i = 0; i < rows; i++) x[i * cols + c] -= d * x[i * cols + p];
                }
            double norm = 0;
            for (int i = 0; i < rows; i++) norm += x[i * cols + c] * x[i * cols + c];
            double inv = norm > 1e-20 * before && norm > 0 ? 1 / Math.sqrt(norm) : 0;
            for (int i = 0; i < rows; i++) x[i * cols + c] *= inv;
        }
        long ops = (long) rows * cols * (2L * cols + 2);  // ~2 przebiegi * c rzutów * 2 pętle + normy
        muls.add(ops);
        adds.add(ops);
    }

    private static void rotate(double[] x, double[] y, double c, double s) {
        for (int i = 0; i < x.length; i++) {
            double xi = x[i], yi = y[i];
            x[i] = c * xi - s * yi;
            y[i] = s * xi + c * yi;
        }
    }

    private static double dot(double[] x, double[] y) {
        double sum = 0;
        for (int i = 0; i < x.length; i++) sum += x[i] * y[i];
        return sum;
    }

    @Override
    protected void multiplyAddImpl(MatrixView<double[]> a, MatrixView<double[]> b, MatrixView<double[]> c) {
        for (int i = 0; i < a.rows; i++)
            for (int k = 0; k < a.cols; k++) {
                double aik = a.data[a.idx(i, k)];
                int cBase = c.idx(i, 0), bBase = b.idx(k, 0);
                for (int j = 0; j < b.cols; j++)
                    c.data[cBase + j] += aik * b.data[bBase + j];
            }
    }
}
