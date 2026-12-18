# Matrix Algorithms

Java implementations of recursive matrix algorithms, with benchmarks and written reports.
This is a university course project (*Algorytmy macierzowe*, AGH University of Krakow, Faculty of Computer Science).

**Status: work in progress.** The course gives new tasks over time. Each task builds on the previous one.

## Tasks

| # | Task | Code | Report | Status |
|---|------|------|--------|--------|
| 1 | Matrix multiplication: Binet, Strassen, Laderman | `src/multiplication` | [sprawozdanie_1.pdf](sprawozdania/sprawozdanie_1/sprawozdanie_1.pdf) | Done |
| 2 | Block LU factorization and matrix inversion | `src/factorization`, `src/inversion` | [sprawozdanie_2.pdf](sprawozdania/sprawozdanie_2/sprawozdanie_2.pdf) | Done |
| 3 | Hierarchical matrix compression of a bitmap (HSV or RGB, own SVD) | `src/compression` | - | In progress |
| 4 | Hierarchical matrix of a 3D grid: matrix-vector and matrix-matrix products | `src/compression` (`GridMain`, `HArithmetic`) | [sprawozdanie_4.pdf](sprawozdania/sprawozdanie_4/sprawozdanie_4.pdf) | Done |

The reports are in Polish.

## How it works

Every algorithm splits a matrix into blocks and calls itself on the blocks.
The recursion stops at a size limit called `leaf`. Below this size, a simple loop does the work.

- **Multiplication.** Binet uses 8 block products. Strassen uses 7. Laderman splits into 3 x 3 blocks and uses 23.
  Any matrix size works, not only powers of 2.
- **LU factorization.** The algorithm has no pivoting. Almost all of its work is matrix multiplication,
  so you can plug in any of the three multiplication methods.
- **Inversion.** The algorithm uses the Schur complement and the same pluggable multiplication.
- **Parallel mode.** Every algorithm has a single-thread version and a `ForkJoinPool` version.
  Both versions do the same floating-point operations.
- **Operation counters.** The code counts every addition and multiplication, so you can compare algorithms
  by operation count and not only by time.
- **No block copies.** A `MatrixView` points into one flat array. A block is a view, not a copy.
- **Compression tree.** A block becomes a leaf `U * DV` when its singular value σ_{r+1} is below δ.
  Otherwise the block is split into children. The split can be fixed (`2x2`, `3x3`, `1x2`, ...)
  or chosen in each node from a list of splits, with a full search (`EXACT`) or a one-level look-ahead (`GREEDY`).
- **Truncated SVD.** Leaves use a randomized SVD that finds only r+1 singular values.
  It needs O((m + n) r) memory, not O(m n). A full one-sided Jacobi SVD is still available for comparison.
  The tree is built in parallel: the children of blocks of 64 x 64 and more are `ForkJoinPool` tasks.
  The random seed of each block comes from its position, so the parallel tree is the same as the single-thread tree.
- **Arithmetic on trees.** `HArithmetic` multiplies a compressed matrix by a vector, and adds and multiplies two compressed matrices,
  without decompression. The result is a tree with the same `r`, δ and `mem`. Both trees must use the same fixed split (`p x p`).

## Selected results

LU factorization of a 2500 x 2500 matrix, one thread (from the second report):

| Method | Time | Multiplications vs. classic |
|--------|------|-----------------------------|
| Classic LU | 2529 ms | 100% |
| Binet | 1970 ms | 100% |
| Strassen | 1607 ms | 72.6% |
| Laderman | 1756 ms | 76.0% |

The parallel version is 4.6 to 5 times faster than the single-thread version for the same method.

![LU factorization time](sprawozdania/sprawozdanie_2/img_2/wykres_czas.png)

## Project layout

```
src/
  common/          Matrix, MatrixView, operation counters, test and benchmark helpers
  multiplication/  Binet, Strassen, Laderman
  factorization/   Block LU
  inversion/       Block inversion
utils/             Python scripts: average benchmark runs, draw charts, find the largest matrix size
sprawozdania/      Reports in Typst (source and PDF) with charts
test_data/         Benchmark output (CSV files)
```

## Run it

You need JDK 25 or newer. The project has no build tool.

```bash
javac -d out src/common/*.java src/multiplication/*.java src/factorization/*.java src/inversion/*.java src/compression/*.java
```

Each task has a `Main` class with the same modes:

| Mode | What it does |
|------|--------------|
| `0` (default) | Run a correctness check and print time and operation counts |
| `1` | Run the benchmark and write CSV files to `test_data/` |
| `2` | Search for the best `leaf` value |

```bash
java -cp out multiplication.Main 0
java -cp out factorization.Main 1
java -cp out inversion.Main 0
```

Task 3 (`compression.Main`) has its own modes. It writes images and CSV files to `test_data/compression/`.

| Mode | What it does |
|------|--------------|
| `0` (default) | Check the SVD, the compression tree and the color conversion |
| `1 <image> [options]` | Make all report images: original, channels, singular values, 6 parameter sets from the task |
| `2 <image> <r> <δ1> <δ2> <δ3> [options]` | Compress with your own parameters, a separate δ for each channel |
| `3 <image> [grid]` | Compare HSV and RGB, splits, search modes and SVD methods. Writes only a CSV file |

Options have the form `key=value`:

| Option | Values | Default |
|--------|--------|---------|
| `color` | `hsv`, `rgb` | `hsv` |
| `splits` | a list of splits, for example `2x2` or `2x2,3x3` or `1x2,2x1` | `2x2` |
| `search` | `exact` (smallest tree, slow for many levels), `greedy` (look one level ahead) | `exact` |
| `svd` | `random` (truncated, fast), `jacobi` (full, exact) | `random` |
| `mem` | `1` (dense leaf when it is smaller than the low-rank leaf), `0` (as in the lecture) | `1` (mode 2 only) |
| `threads` | number of threads, `1` = one thread | number of logical processors |

Mode 1 writes to `test_data/compression/<color>_<splits>_<svd>/`. The leaves store `float` values.
The CSV files give the size as a count of numbers (`ratio`, as in the lecture) and in bytes
(`byte_ratio`, compared with 1 byte for each pixel and channel), and the error as RMSE and PSNR.

Mode 3 runs every combination of a grid. Each `key=value` option narrows one axis of the grid.
Lists use commas, and split sets use semicolons:
`sets` (for example `2x2;1x2,2x1`), `search`, `svd`, `color`, `k` (δ = σ_k of the whole channel), `r`, `mem`, `out` (CSV file name).
The default grid is the task configuration (k = 512, 256, 1) with all methods.

```bash
java -cp out compression.Main 1 photo.jpg color=rgb
java -cp out compression.Main 3 photo.jpg "sets=2x2;1x2,2x1;2x2,3x3" search=greedy svd=random k=64,256 mem=1 out=greedy.csv
python utils/plot_compare.py test_data/compression/greedy.csv "2x2;1x2+2x1;2x2+3x3"
java -cp out compression.Main 2 photo.jpg 4 300 180 90 splits=1x2,2x1 search=greedy
python utils/plot_singular_values.py test_data/compression/rgb_2x2_random/singular_values.csv
```

Task 4 has its own main class, `compression.GridMain`. It writes images and `results.csv` to `test_data/grid/`.

| Mode | What it does |
|------|--------------|
| `0` (default) | Check the grid matrix and the arithmetic against dense matrices |
| `1 [k]` | Compress the matrix of a 2^k x 2^k x 2^k grid for 2, 3, ..., k (default 4), multiply it by a vector and by itself |

For k = 5 the dense matrix needs 8 GB, so give Java a larger heap:

```bash
java -Xmx20g -cp out compression.GridMain 1 5
python utils/plot_grid.py test_data/grid/results.csv
```

The Python scripts in `utils/` need Python 3 and `matplotlib`.

```bash
python utils/average_runs.py test_data/multiplication
```

## Notes

- LU has no pivoting. It needs a matrix with nonzero leading principal minors.
  The benchmarks use diagonally dominant matrices, which meet this condition.
- Every algorithm result is compared with a classic algorithm. The reports also compare small cases with Octave.
