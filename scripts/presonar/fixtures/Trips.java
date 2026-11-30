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

    int local() {
        int result = compute();
        return result;
    }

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
}
