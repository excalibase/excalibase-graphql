import java.util.List;
import java.util.Map;
import java.util.function.Function;

class Trips {
    String first() { return "duplicated-value"; }
    String second() { return "duplicated-value"; }
    String third() { return "duplicated-value"; }

    void eight(int a, int b, int c, int d, int e, int f, int g, int h) { }
    void seven(int a, int b, int c, int d, int e, int f, int g) { }

    int unusedLocal() {
        int leftover = 3;
        return 1;
    }

    Function<String, Integer> lambda() { return s -> s.length(); }

    int compute() { return 1; }

    void empty() { }

    int tangled(int x, List<Integer> xs) {
        int n = 0;
        for (int i : xs) {
            if (i > x) {
                for (int j : xs) {
                    if (j > i) {
                        if (j % 2 == 0 && i % 3 == 0 || j == x) {
                            n++;
                        } else if (j == 3) {
                            n--;
                        }
                    }
                }
            }
        }
        return n;
    }

    int sixteen(int x) {
        int n = 0;
        if (x > 0) {
            n++;
        }
        if (x > 1) {
            n++;
        }
        if (x > 2) {
            n++;
        }
        if (x > 3) {
            n++;
        }
        if (x > 4) {
            n++;
        }
        if (x > 5) {
            n++;
        }
        if (x > 6) {
            n++;
        }
        if (x > 7) {
            n++;
        }
        if (x > 8) {
            n++;
        }
        if (x > 9) {
            n++;
        }
        if (x > 10) {
            n++;
        }
        if (x > 11) {
            n++;
        }
        if (x > 12) {
            n++;
        }
        if (x > 13) {
            n++;
        }
        if (x > 14) {
            n++;
        }
        if (x > 15) {
            n++;
        }
        return n;
    }
}
