// SPDX-License-Identifier: EPL-1.0
// Load every integration without opening a user profile or starting an index.
public final class PortableProbe {
    public static void main(String[] args) throws Exception {
        for (String type : new String[] {
                "DeskUI", "DeskSettings", "DeskSearch", "FragmentSearch", "FragmentSlides", "FolderMonitor",
                "LibraryStatus", "IndexSchedule", "IndexBreakdown", "PdfOpen", "PreviewText", "OcrPage", "OcrWorker",
                "IdleMemory", "StartupRegistration", "IndexDelta", "IndexDuplicates", "IndexMaintenance", "IndexThrottle",
                "LibraryTools", "MatchLocations", "OcrFailure", "OcrPages", "OcrText", "OcrView",
                "OcrSession", "OcrCoverage", "OcrQuality", "OcrFusion", "OcrLanguages", "DeskSettings$OcrChoice",
                "QueryFilters", "QueryPanel", "QueryShelf", "SearchMatch", "SearchQuery", "SearchRegex",
                "ShareServer", "SharePage", "ShareCertificate", "SharePanel", "com.sun.net.httpserver.HttpsServer",
                "IndexReuse", "PreviewMatch", "RichSlides", "FormatSupport", "FormatArchive", "FormatDocuments", "FormatXml", "FormatBinary", "FormatOfd", "FormatWorkbook",
                "OcrBackground", "OcrQueue", "OcrQueuePanel", "SearchVariants",
                "DeskTabs", "DeskActions", "QuickSearch", "ResultFiles", "ResourcePanel", "FilterPresets", "FolderRequests",
                "IndexTextCache", "IndexJournal", "IndexResources", "IndexFailures", "IndexCompression", "WorkbookReader", "OfficeRecovery",
                "SearchReport", "SearchCandidates", "SearchRank", "SearchPinyin", "SearchFuzzy", "SearchGroups",
                "PreviewCenter", "PreviewSurface", "PreviewPipe", "VisualPage", "DocumentRenderer",
                "RichOffice", "RichWorkbook", "RichDocument", "ViewOcr",
                "WindowsHotkey", "WakeSupport", "org.apache.lucene.index.IndexWriter",
                "org.apache.lucene.index.DirectoryReader", "com.sun.jna.Function", "net.sourceforge.docfetcher.model.IndexRegistry",
                "org.apache.pdfbox.pdmodel.PDDocument", "org.ansj.lucene6.AnsjAnalyzer" }) {
            Class.forName(type, false, PortableProbe.class.getClassLoader());
        }
        if (PortableProbe.class.getResource("/pinyin.txt") == null)
            throw new IllegalStateException("Missing pinyin dictionary");
        if (!new java.io.File(DeskStart.classes(), "DeskOCR.ps1").isFile())
            throw new IllegalStateException("Missing Windows OCR script");
        if (!PortableUpdates.available() || PortableUpdates.version().isEmpty())
            throw new IllegalStateException("Missing portable distribution metadata");
    }
}
