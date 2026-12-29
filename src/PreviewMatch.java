// SPDX-License-Identifier: EPL-1.0
/** Isolated readers get the matching flags and query-specific variants, never the user profile. */
final class PreviewMatch {
    private PreviewMatch() {}
    static boolean han() {
        DeskStart.Config config = DeskLibrary.cfg;
        return config == null ? Boolean.getBoolean("desk.preview.han") : config.hanVariants;
    }
    static boolean ids() {
        DeskStart.Config config = DeskLibrary.cfg;
        return config == null ? Boolean.getBoolean("desk.preview.ids") : config.idVariants;
    }
    static FragmentSearch.Needle needle(String term) {
        return new FragmentSearch.Needle(term, false, false, han(), ids());
    }
    static boolean contains(String text, String term) {
        return !term.isEmpty() && needle(term).find(text, 0) != null;
    }
}
