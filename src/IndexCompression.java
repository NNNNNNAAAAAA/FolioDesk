// SPDX-License-Identifier: EPL-1.0

import org.apache.lucene.codecs.Codec;
import org.apache.lucene.codecs.lucene50.Lucene50StoredFieldsFormat.Mode;
import org.apache.lucene.codecs.lucene62.Lucene62Codec;

/**
 * DocFetcher 1.1.27 creates its IndexWriterConfig using Lucene's default
 * codec. Its single, serialized update worker owns this scope. No forced
 * merges or rewrites of existing segments. Normal readers understand both.
 */
final class IndexCompression implements AutoCloseable {
    private final Codec previous;
    private Codec installed;

    IndexCompression(boolean enabled) {
        previous = Codec.getDefault();
        IndexResources.codecState = "";
        if (!enabled) return;
        if (previous.getClass() != Lucene62Codec.class) {
            IndexResources.codecState = "当前引擎保留原压缩方式";
            return;
        }
        installed = new Lucene62Codec(Mode.BEST_COMPRESSION);
        Codec.setDefault(installed);
        IndexResources.codecState = "高压缩 · 新写入的存储字段";
    }

    @Override public void close() {
        if (installed != null && Codec.getDefault() == installed) Codec.setDefault(previous);
    }
}
