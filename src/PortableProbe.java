// SPDX-License-Identifier: EPL-1.0
// Load every integration without opening a user profile or starting an index.
public final class PortableProbe {
    public static void main(String[] args) throws Exception {
        for (String type : new String[] {
                "DeskUI", "DeskSettings", "DeskSearch", "FragmentSearch", "FragmentSlides", "FolderMonitor",
                "LibraryStatus", "IndexBreakdown", "PdfOpen", "PreviewText", "OcrPage", "OcrWorker",
                "org.apache.lucene.index.DirectoryReader", "com.sun.jna.Function", "net.sourceforge.docfetcher.model.IndexRegistry",
                "org.apache.pdfbox.pdmodel.PDDocument", "org.ansj.lucene6.AnsjAnalyzer" }) {
            Class.forName(type, false, PortableProbe.class.getClassLoader());
        }
        if (!PortableUpdates.available() || PortableUpdates.version().isEmpty())
            throw new IllegalStateException("Missing portable distribution metadata");
    }
}
