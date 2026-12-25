package com.github.ozanaaslan.ts3jbridge.shadow;

import java.awt.BorderLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.util.List;
import java.util.Map;
import javax.swing.BorderFactory;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextField;

/** What the server knows about somebody, as TeamSpeak shows it for a connection. On Swing's thread. */
final class InfoView extends JPanel {

    private static final long serialVersionUID = 1L;
    private transient List<String> names = List.of();
    private transient List<JTextField> values = List.of();
    private final JPanel table = new Look.Card(new GridBagLayout());

    /** @param picture the avatar, or null */
    InfoView(String name, java.awt.Image picture) {
        super(new BorderLayout(0, 14));
        setBackground(Look.background());
        setBorder(BorderFactory.createEmptyBorder(18, 18, 18, 18));
        JPanel head = new JPanel(new BorderLayout(14, 0));
        head.setOpaque(false);
        head.add(new Look.Badge(Look.highlight(), null, name, picture), BorderLayout.WEST);
        JLabel title = new JLabel(name);
        title.setFont(Look.bold(this).deriveFont(getFont().getSize2D() * 1.45f));
        title.setForeground(Look.text());
        head.add(title, BorderLayout.CENTER);
        add(head, BorderLayout.NORTH);
        table.setBorder(BorderFactory.createEmptyBorder(10, 16, 10, 16));
        JPanel top = new JPanel(new BorderLayout());
        top.setOpaque(false);
        top.add(table, BorderLayout.NORTH);
        add(top, BorderLayout.CENTER);
    }

    /** Made once, then only the values change, so that they can be selected and copied. */
    void show(Map<String, String> rows) {
        List<String> now = List.copyOf(rows.keySet());
        if (!now.equals(names)) {
            names = now;
            table.removeAll();
            values = now.stream().map(n -> value()).toList();
            GridBagConstraints c = new GridBagConstraints();
            c.anchor = GridBagConstraints.WEST;
            c.insets = new Insets(3, 0, 3, 16);
            for (int i = 0; i < now.size(); i++) {
                JLabel name = new JLabel(now.get(i));
                name.setForeground(Look.quiet());
                name.setLabelFor(values.get(i));
                c.gridy = i;
                c.gridx = 0;
                c.weightx = 0;
                c.fill = GridBagConstraints.NONE;
                table.add(name, c);
                c.gridx = 1;
                c.weightx = 1;
                c.fill = GridBagConstraints.HORIZONTAL;
                table.add(values.get(i), c);
            }
            revalidate();
        }
        int i = 0;
        for (String v : rows.values()) {
            JTextField f = values.get(i++);
            if (!f.getText().equals(v)) {
                f.setText(v);
                f.setCaretPosition(0);
            }
        }
        repaint();
    }

    private static JTextField value() {
        JTextField f = new JTextField();
        f.setEditable(false);
        f.setOpaque(false);
        f.setBorder(null);
        f.setBackground(new java.awt.Color(0, 0, 0, 0));
        f.setForeground(Look.text());
        return f;
    }

    /** @param seconds such as 3725, which is 1 h 2 min */
    static String time(long seconds) {
        long d = seconds / 86_400;
        long h = seconds / 3600 % 24;
        long m = seconds / 60 % 60;
        return d > 0 ? d + " d " + h + " h" : h > 0 ? h + " h " + m + " min" : m > 0 ? m + " min " + seconds % 60 + " s" : Math.max(0, seconds) + " s";
    }
}
