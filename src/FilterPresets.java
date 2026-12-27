// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import javax.swing.*;
import javax.swing.border.EmptyBorder;

/** Reusable filters, independent of the text field, query mode and search history. */
final class FilterPresets extends DeskUI {
    private static final Path FILE = home.toPath().resolve("filter-presets.dat");
    private static final int MAGIC = 0x46444631, LIMIT = 30;

    static final class Entry {
        final String name, directory;
        final QueryFilters rules;
        final int type, range, order;
        Entry(String label, String directory, QueryFilters rules, int type, int range, int order) {
            name = label.trim();
            if (name.isEmpty() || name.length() > 48 || name.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("方案名须为 1 至 48 个字符。");
            if (directory.length() > 4096 || directory.chars().anyMatch(Character::isISOControl)
                    || type < 0 || type >= types.length || range < 0 || range > 3 || order < 0 || order > 4)
                throw new IllegalArgumentException("筛选条件无效。");
            this.directory = directory;
            this.rules = rules;
            this.type = type;
            this.range = range;
            this.order = order;
        }

        static Entry capture(String name) {
            File dir = selectedRoot();
            return new Entry(name, dir == null ? "" : dir.getPath(), advancedFilters, filter, age, sort);
        }

        String summary() {
            StringBuilder desc = new StringBuilder(directory.isEmpty() ? "所有目录" : directory);
            desc.append("\n").append(types[type]).append("    ").append(agePicker.getItemAt(range))
                .append("    ").append(orderPicker.getItemAt(order));
            if (!rules.path.isEmpty()) desc.append("\n路径包含    ").append(rules.path);
            if (!rules.extensions.isEmpty()) desc.append("\n扩展名    ").append(rules.extensions);
            if (!rules.minimum.isEmpty()) desc.append("\n最小    ").append(rules.minimum).append(" MiB");
            if (!rules.maximum.isEmpty()) desc.append("\n最大    ").append(rules.maximum).append(" MiB");
            if (!rules.exclude.isEmpty()) desc.append("\n排除    ").append(rules.exclude);
            if (rules.sensitive) desc.append("\n区分大小写");
            if (rules.words) desc.append("\n整词匹配");
            return desc.toString();
        }

        void apply() throws IOException {
            if (searchMode == Config.ADVANCED && rules.hasTextRules())
                throw new IOException("包含文字条件，请先切换到其他搜索模式。");
            if (!directory.isEmpty()) FolderRequests.select(directory);
            else { folderScope = 0; subfolder = null; }
            advancedFilters = rules;
            filter = type;
            age = range;
            sort = order;
            DeskTabs.syncControls();
            applyScope();
        }

        @Override public String toString() { return name; }
    }

    private static boolean present() throws IOException {
        try {
            BasicFileAttributes a = Files.readAttributes(FILE, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!a.isRegularFile() || a.isOther() || a.isSymbolicLink() || a.size() > 600000)
                throw new IOException("方案文件异常，未改动原文件。");
            return true;
        } catch (NoSuchFileException e) { return false; }
    }

    static List<Entry> read() throws IOException {
        List<Entry> entries = new ArrayList<>();
        if (!present()) return entries;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(
                Files.newInputStream(FILE, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)))) {
            if (in.readInt() != MAGIC) throw new IOException("方案版本无法识别，已保留原文件。");
            int count = in.readUnsignedByte();
            if (count > LIMIT) throw new IOException("方案数量超出上限。");
            for (int i = 0; i < count; i++) {
                String name = in.readUTF(), directory = in.readUTF();
                QueryFilters rules = new QueryFilters(in.readUTF(), in.readUTF(), in.readUTF(), in.readUTF(),
                        in.readUTF(), in.readBoolean(), in.readBoolean());
                if (entries.stream().anyMatch(a -> a.name.equalsIgnoreCase(name))) throw new IOException("存在重复方案。");
                entries.add(new Entry(name, directory, rules, in.readUnsignedByte(), in.readUnsignedByte(), in.readUnsignedByte()));
            }
            if (in.read() != -1) throw new IOException("方案内容异常。");
        } catch (IllegalArgumentException | EOFException e) {
            throw new IOException("无法读取方案，已保留原文件。", e);
        }
        return entries;
    }

    static List<Entry> edit(Entry value, boolean remove) throws IOException {
        List<Entry> entries = read();
        boolean same = entries.removeIf(e -> e.name.equalsIgnoreCase(value.name));
        if (!remove) {
            if (same) throw new IOException("方案名已存在，请使用其他名称。");
            if (entries.size() >= LIMIT) throw new IOException("最多 30 个方案，请先移除一项。");
            entries.add(0, value);
        }
        Path tmp = Files.createTempFile(FILE.getParent(), "filters-", ".part");
        try {
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                out.writeInt(MAGIC);
                out.writeByte(entries.size());
                for (Entry entry : entries) {
                    out.writeUTF(entry.name);
                    out.writeUTF(entry.directory);
                    QueryFilters r = entry.rules;
                    for (String field : new String[]{r.path, r.extensions, r.minimum, r.maximum, r.exclude}) out.writeUTF(field);
                    out.writeBoolean(r.sensitive);
                    out.writeBoolean(r.words);
                    out.writeByte(entry.type);
                    out.writeByte(entry.range);
                    out.writeByte(entry.order);
                }
            }
            present();
            Files.move(tmp, FILE, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
        return entries;
    }

    private final JDialog dialog = QueryPanel.dialog(frame, "筛选方案", 690, 474);
    private final JList<Entry> list = new JList<>();
    private final JTextField name = QueryPanel.field("", "输入一个新的方案名");
    private final JLabel message = label("正在读取…", 12, false, hint);
    private final JTextArea details = new JTextArea();
    private final Btn add, remove, apply;
    private boolean loading;

    private FilterPresets() {
        dialog.add(QueryPanel.heading("筛选方案", "保存目录、类型、时间、排序和组合筛选。应用时沿用当前搜索词与搜索模式。"), "North");
        JPanel center = pane(0, 12);
        JPanel editor = pane(9, 0);
        editor.add(label("方案名", 13, true, ink), "West");
        editor.add(name);
        add = new Btn("保存当前筛选", 1, () -> {
            try { load(Entry.capture(name.getText()), false); }
            catch (IllegalArgumentException e) { message.setText(e.getMessage()); }
        });
        editor.add(add, "East");
        center.add(editor, "North");
        JPanel body = new JPanel(new GridLayout(1, 2, 10, 0));
        body.setOpaque(false);
        list.setBackground(paper);
        list.setSelectionBackground(tint);
        list.setSelectionForeground(blue);
        list.setForeground(ink);
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.getAccessibleContext().setAccessibleName("我的筛选方案");
        list.setFixedCellHeight(37);
        list.setCellRenderer((source, entry, i, selected, focused) -> {
            JLabel text = label(entry.name, 14, selected, selected ? blue : ink);
            text.setBorder(new EmptyBorder(4, 12, 4, 12));
            text.setOpaque(true);
            text.setBackground(selected ? tint : paper);
            return text;
        });
        body.add(scroll(list));
        details.setBackground(paper);
        details.setForeground(ink);
        details.setFont(font(14, false));
        details.setLineWrap(true);
        details.setEditable(false);
        details.setMargin(new Insets(12, 12, 12, 12));
        details.getAccessibleContext().setAccessibleName("方案条件");
        body.add(scroll(details));
        center.add(body);
        dialog.add(center);
        JPanel bottom = pane(6, 8);
        bottom.add(message);
        remove = new Btn("删除", 0, () -> {
            Entry item = list.getSelectedValue();
            if (item != null && JOptionPane.showConfirmDialog(dialog, "删除选中的筛选方案？", "删除方案",
                    JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) load(item, true);
        });
        apply = new Btn("应用方案", 2, () -> {
            try {
                Entry item = list.getSelectedValue();
                if (item == null || busy || loading) return;
                item.apply();
                dialog.dispose();
                input.requestFocusInWindow();
            } catch (IOException e) { message.setText(e.getMessage()); }
        });
        JPanel actions = row(6);
        actions.add(remove);
        actions.add(new Btn("关闭", 0, dialog::dispose));
        actions.add(apply);
        bottom.add(actions, "East");
        dialog.add(bottom, "South");
        name.addActionListener(e -> add.doClick());
        list.addListSelectionListener(e -> updateSelection());
        load(null, false);
    }

    private void updateSelection() {
        Entry entry = list.getSelectedValue();
        details.setText(entry == null ? "当前条件\n\n" + Entry.capture("当前").summary() : entry.summary());
        details.setCaretPosition(0);
        add.setEnabled(!loading);
        remove.setEnabled(!loading && entry != null);
        apply.setEnabled(!loading && entry != null);
    }

    private void load(Entry entry, boolean remove) {
        if (loading) return;
        loading = true;
        updateSelection();
        worker.execute(() -> {
            try {
                List<Entry> saved = entry == null ? read() : edit(entry, remove);
                SwingUtilities.invokeLater(() -> {
                    loading = false;
                    list.setListData(saved.toArray(new Entry[0]));
                    if (!saved.isEmpty()) list.setSelectedIndex(0);
                    if (entry != null && !remove) name.setText("");
                    message.setText(saved.isEmpty() ? "还没有方案，先保存当前条件。" : "已保存 " + saved.size() + " 个方案");
                    updateSelection();
                });
            } catch (Exception e) {
                SwingUtilities.invokeLater(() -> {
                    loading = false;
                    updateSelection();
                    message.setText(e.getMessage());
                });
            }
        });
    }

    static void showList() {
        if (settings || busy) return;
        QueryPanel.present(new FilterPresets().dialog);
    }
}
