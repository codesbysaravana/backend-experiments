import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

public class PracticeKVCache {
    static final int NUM_LAYERS = 12;
    static final int MAX_TOKENS = 2000;
    static final int HIDDEN_DIM = 768;
    static final int FLOATS_PER_LAYER = MAX_TOKENS * HIDDEN_DIM;
    static final long BYTES_PER_CACHE = (long) NUM_LAYERS * 2L * FLOATS_PER_LAYER * ValueLayout.JAVA_FLOAT.byteSize();
}