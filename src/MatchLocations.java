// SPDX-License-Identifier: EPL-1.0

import java.awt.BorderLayout;
import java.awt.event.*;
import java.util.ArrayList;
import java.util.List;
import javax.swing.*;
import javax.swing.border.EmptyBorder;

/** Show verified offsets without opening or retaining a second copy of the source. */
final class MatchLocations extends DeskUI {
    private MatchLocations() {}

    static List<String> rows(Hit hit, String text, List<int[]> ranges) {
        List<String> rows = new ArrayList<>();
        boolean original = hit.markup != null;
        int n = original ? hit.markup.positions.size() : ranges.size();
        for (int i = 0; i < n; i++) {
            int offset = original ? hit.markup.positions.get(i) : ranges.get(i)[0];
            String context = "超出当前预览范围";
            if (i < ranges.size()) {
                int[] range = ranges.get(i);
                int start = Math.max(0, range[0] - 13);
                int end = Math.min(text.length(), range[0] + 55);
                if (start > 0 && start < text.length() && Character.isLowSurrogate(text.charAt(start))) --start;
                if (end < text.length() && Character.isLowSurrogate(text.charAt(end))) --end;
                if (end > start) context = text.substring(start, end).replaceAll("\\s+", " ");
            }
            rows.add((i + 1) + "     ·     位置 " + (offset + 1) + "      " + context);
        }
        return rows;
    }

    static void openList() {
        if (settings || querying || busy || selected == null || highlights.isEmpty()) return;
        Hit target = selected;
        int generation = view;
        String unit = target.markup == null ? "预览片段" : target.markup.ocr ? "OCR 当前页"
                : target.markup.filename ? "文件名" : target.markup.complete ? "提取的正文" : "本次提取片段";
        List<String> data = rows(target, content.getText(), highlights);
        String count = (target.countComplete ? "" : "至少 ") + Math.max(data.size(), target.matchCount);
        JDialog d = QueryPanel.dialog(frame, "命中位置", 670, 470);
        d.add(QueryPanel.heading(count + " 处命中    ·    " + unit,
                "位置从 1 开始，按 UTF-16 计数。最多列出前 250 处，可跳到已预览的片段。"), BorderLayout.NORTH);
        JList<String> list = new JList<>(data.toArray(new String[0]));
        list.getAccessibleContext().setAccessibleName("命中位置列表");
        list.setFixedCellHeight(39);
        list.setBackground(paper);
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setCellRenderer((source, item, i, active, focus) -> {
            JLabel cell = label(item, 13, false, active ? blue : i < highlights.size() ? ink : hint);
            cell.setOpaque(true);
            cell.setBorder(new EmptyBorder(6, 12, 6, 12));
            cell.setBackground(active ? tint : paper);
            return cell;
        });
        d.add(scroll(list));
        addControls(d, list, target, generation);
        list.setSelectedIndex(Math.min(highlightIndex, data.size() - 1));
        SwingUtilities.invokeLater(() -> list.ensureIndexIsVisible(list.getSelectedIndex()));
        QueryPanel.present(d);
    }

    private static void addControls(JDialog d, JList<String> list, Hit target, int generation) {
        Btn locate = new Btn("跳到预览", 2, () -> {
            int i = list.getSelectedIndex();
            if (i < 0 || i >= highlights.size() || selected != target || generation != view) return;
            d.dispose();
            highlightIndex = i;
            moveMatch(0);
        });
        list.addListSelectionListener(e -> locate.setEnabled(list.getSelectedIndex() >= 0
                && list.getSelectedIndex() < highlights.size()));
        list.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                int i = list.locationToIndex(e.getPoint());
                if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e) && i >= 0
                        && list.getCellBounds(i, i).contains(e.getPoint())) locate.doClick();
            }
        });
        JPanel actions = row(6);
        actions.add(locate);
        actions.add(new Btn("关闭", 0, d::dispose));
        d.add(actions, BorderLayout.SOUTH);
        d.getRootPane().setDefaultButton(locate);
    }
}
