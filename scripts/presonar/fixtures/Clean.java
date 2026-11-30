import java.util.List;

class Clean {
    void seven(int a, int b, int c, int d, int e, int f, int g) { // nothing to do
    }

    String once() { return "single-use"; }

    int sum(List<Integer> xs) {
        int n = 0;
        for (int x : xs) {
            n += x;
        }
        return n;
    }

    void commented() {
        // intentionally empty
    }

    int fifteen(int x) {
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
        return n;
    }
}
