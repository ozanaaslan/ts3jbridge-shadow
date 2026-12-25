package com.github.ozanaaslan.ts3jbridge.shadow;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.event.AncestorEvent;
import javax.swing.event.AncestorListener;
import javax.swing.text.JTextComponent;

/** The windows that ask something. */
final class Question {

    private Question() {}

    /** One line to fill in. */
    record Field(String label, String value, boolean secret, boolean check, boolean tall, List<String> choices, String tab) {
        Field(String label, String value, boolean secret) {
            this(label, value, secret, false, false, List.of(), "");
        }

        /** One of these; the answer is its text. */
        static Field choice(String label, String value, List<String> choices) {
            return new Field(label, value, false, false, false, List.copyOf(choices), "");
        }

        /** On a tab of the {@link ChannelWindow}. */
        Field on(String name) {
            return new Field(label, value, secret, check, tall, choices, name);
        }

        /** With several lines. */
        static Field tall(String label, String value) {
            return new Field(label, value, false, false, true, List.of(), "");
        }

        int height() {
            return tall ? 150 : check ? 30 : 58;
        }

        /** To tick; the answer is "yes" or empty. */
        static Field check(String label, boolean on) {
            return new Field(label, on ? "yes" : "", false, true, false, List.of(), "");
        }
    }

    private static final java.util.Set<String> DANGER = java.util.Set.of("Yes", "Delete", "Kick", "Ban", "Report", "Warn", "Release", "Trust the new one");

    /** How high the window has to be. */
    static int height(String text, List<Field> fields, int wide) {
        String more = text.contains("\n") ? text.substring(text.indexOf('\n') + 1) : "";
        int lines = more.isEmpty() ? 0 : java.util.Arrays.stream(more.split("\n", -1)).mapToInt(l -> 1 + l.length() * 7 / (wide - 100)).sum();
        return 100 + Math.max(44, 28 + lines * 18) + (fields.isEmpty() ? 0 : 34 + fields.stream().mapToInt(Field::height).sum());
    }

    /** What it is about: the first line large, the others below it. */
    private static JComponent about(String text, Icons icon, Color color, int wide) {
        int end = text.indexOf('\n');
        JPanel all = clear(new BorderLayout(14, 0));
        JPanel left = clear(new BorderLayout());
        left.add(new Look.Badge(color, icon, "", null), BorderLayout.NORTH);
        all.add(left, BorderLayout.WEST);
        JPanel words = clear(new BorderLayout(0, 3));
        JTextArea title = words(end < 0 ? text : text.substring(0, end));
        title.setFont(Look.bold(title).deriveFont(title.getFont().getSize2D() * 1.25f));
        title.setSize(wide - 100, 1000);
        words.add(title, end < 0 ? BorderLayout.CENTER : BorderLayout.NORTH);
        title.setBorder(BorderFactory.createEmptyBorder(end < 0 ? 12 : 2, 0, 0, 0));
        if (end >= 0) {
            JTextArea more = words(text.substring(end + 1).strip());
            more.setForeground(Look.quiet());
            more.setSize(wide - 100, 1000); // so that it knows how high it is with these lines
            words.add(more, BorderLayout.CENTER);
        }
        all.add(words, BorderLayout.CENTER);
        return all;
    }

    private static JPanel clear(java.awt.LayoutManager layout) {
        JPanel p = new JPanel(layout);
        p.setOpaque(false);
        return p;
    }

    private static JPanel window(String text, String yes, int wide) {
        JPanel all = new JPanel(new BorderLayout(0, 14));
        all.setBackground(Look.background());
        all.setBorder(BorderFactory.createEmptyBorder(18, 18, 16, 18));
        boolean danger = DANGER.contains(yes);
        Icons icon = danger ? Icons.WARNING : switch (yes) {
            case "Send", "Poke", "OK" -> Icons.MESSAGE;
            case "Use", "Switch" -> Icons.KEY;
            case "Accept", "Call", "Add", "Answer", "Join", "Give", "Set Away", "Allow" -> Icons.PERSON;
            default -> Icons.PENCIL;
        };
        all.add(about(text, icon, danger ? Look.RED : icon == Icons.KEY ? new Color(0xd9942b) : Look.highlight(), wide), BorderLayout.NORTH);
        return all;
    }

    private static Look.Flat main(String yes, Runnable action) {
        return new Look.Flat(yes, true, DANGER.contains(yes) ? Look.RED : null, action);
    }

    /** A text and lines to fill in; the answer is null if the user cancels. The first line of the text is the title. */
    static JComponent of(int wide, String text, List<Field> fields, String yes, Consumer<List<String>> answer) {
        JPanel all = window(text, yes, wide);
        JPanel lines = new Look.Card(null);
        lines.setLayout(new BoxLayout(lines, BoxLayout.Y_AXIS));
        lines.setBorder(BorderFactory.createEmptyBorder(12, 14, 4, 14));
        List<JComponent> made = new ArrayList<>();
        Runnable done = () -> answer.accept(made.stream().map(c -> c instanceof JTextComponent t ? t.getText() : c instanceof Look.Choice<?> l ? String.valueOf(l.getSelectedItem()) : ((JCheckBox) c).isSelected() ? "yes" : "").toList());
        for (Field f : fields) {
            JComponent c;
            JComponent shown;
            if (f.check()) {
                c = shown = new Look.Toggle(f.label(), !f.value().isEmpty());
            } else if (!f.choices().isEmpty()) {
                Look.Choice<String> list = new Look.Choice<>(f.choices().toArray(String[]::new));
                list.setSelectedItem(f.value());
                list.setMaximumSize(new Dimension(Integer.MAX_VALUE, list.getPreferredSize().height));
                c = shown = list;
            } else if (f.tall()) {
                JTextArea area = new JTextArea(f.value(), 5, 20);
                area.setLineWrap(true);
                area.setWrapStyleWord(true);
                like(area);
                area.setBorder(BorderFactory.createEmptyBorder(5, 8, 5, 8));
                area.setFocusTraversalKeys(java.awt.KeyboardFocusManager.FORWARD_TRAVERSAL_KEYS, null); // Tab goes on, as in the lines
                area.setFocusTraversalKeys(java.awt.KeyboardFocusManager.BACKWARD_TRAVERSAL_KEYS, null);
                JScrollPane pane = new JScrollPane(area, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
                pane.setBorder(BorderFactory.createLineBorder(Look.line()));
                Look.slimScrollBar(pane.getVerticalScrollBar());
                c = area;
                shown = pane;
            } else {
                JTextField line = f.secret() ? new JPasswordField(f.value()) : new JTextField(f.value());
                like(line);
                line.setBorder(new Look.FieldBorder());
                line.addActionListener(e -> done.run());
                line.setMaximumSize(new Dimension(Integer.MAX_VALUE, line.getPreferredSize().height));
                c = shown = line;
            }
            if (!f.check()) {
                JLabel label = new JLabel(f.label());
                label.setForeground(Look.quiet());
                label.setLabelFor(c);
                label.setAlignmentX(Component.LEFT_ALIGNMENT);
                lines.add(label);
                lines.add(Box.createVerticalStrut(4));
            }
            shown.setAlignmentX(Component.LEFT_ALIGNMENT);
            lines.add(shown);
            lines.add(Box.createVerticalStrut(f.check() ? 4 : 10));
            made.add(c);
        }
        if (!fields.isEmpty()) {
            all.add(lines, BorderLayout.CENTER);
            all.addAncestorListener(new AncestorListener() {
                @Override
                public void ancestorAdded(AncestorEvent e) {
                    made.get(0).requestFocusInWindow();
                }

                @Override
                public void ancestorRemoved(AncestorEvent e) { }

                @Override
                public void ancestorMoved(AncestorEvent e) { }
            });
        }
        JPanel row = clear(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        row.add(new Look.Flat("Cancel", false, () -> answer.accept(null)));
        row.add(Box.createHorizontalStrut(8));
        row.add(main(yes, done));
        all.add(row, BorderLayout.SOUTH);
        return all;
    }

    /** A question with two or three buttons. */
    static JComponent of(int wide, String text, String no, String always, String yes, Consumer<String> answer) {
        JPanel all = window(text, yes, wide);
        JPanel row = clear(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        if (!no.isEmpty()) {
            row.add(new Look.Flat(no, false, () -> answer.accept(no)));
            row.add(Box.createHorizontalStrut(8));
        }
        if (!always.isEmpty()) {
            row.add(new Look.Flat(always, false, () -> answer.accept(always)));
            row.add(Box.createHorizontalStrut(8));
        }
        row.add(main(yes, () -> answer.accept(yes)));
        all.add(row, BorderLayout.SOUTH);
        return all;
    }

    /** Some looks give the kinds of text fields different colours. */
    private static void like(JTextComponent c) {
        JTextField usual = new JTextField();
        c.setFont(usual.getFont());
        c.setBackground(usual.getBackground());
        c.setForeground(usual.getForeground());
        c.setCaretColor(usual.getForeground());
    }

    private static JTextArea words(String text) {
        JTextArea words = new JTextArea(text);
        words.setEditable(false);
        words.setFocusable(false);
        words.setLineWrap(true);
        words.setWrapStyleWord(true);
        words.setOpaque(false);
        words.setBorder(null);
        words.setBackground(new Color(0, 0, 0, 0)); // some looks paint it although it is not opaque
        words.setFont(new JLabel().getFont());
        words.setForeground(Look.text());
        return words;
    }
}
