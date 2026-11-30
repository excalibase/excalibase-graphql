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
}
