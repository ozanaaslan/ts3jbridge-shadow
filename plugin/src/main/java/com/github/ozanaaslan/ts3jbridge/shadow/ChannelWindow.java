package com.github.ozanaaslan.ts3jbridge.shadow;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.GridLayout;
import java.awt.Insets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.swing.BorderFactory;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JRadioButton;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JSeparator;
import javax.swing.JTabbedPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;

/** Creates and edits channels: laid out like TeamSpeak's own window, with the usual controls. What the user may not change is grey. */
final class ChannelWindow {

    static final int WIDE = 446;
    static final int HIGH = 440;
    private static final String SAME = "\0\0\0\0\0\0\0\0"; // shown as dots: there is a password

    private final Map<String, Question.Field> fields = new HashMap<>();
    private final Map<String, Supplier<String>> values = new HashMap<>();

    private ChannelWindow(List<Question.Field> all) {
        all.forEach(f -> fields.put(f.label(), f));
    }

    static JComponent of(List<Question.Field> fields, Consumer<List<String>> answer) {
        ChannelWindow w = new ChannelWindow(fields);
        return w.build(() -> answer.accept(fields.stream().map(f -> w.values.get(f.label()).get()).toList()), () -> answer.accept(null));
    }

    /** One line to type, as TeamSpeak asks for a privilege key. */
    static JComponent line(String label, Consumer<List<String>> answer) {
        JTextField line = new JTextField(26);
        Runnable done = () -> answer.accept(List.of(line.getText().strip()));
        line.addActionListener(e -> done.run());
        JPanel all = new JPanel(new BorderLayout(0, 6));
        all.setBorder(BorderFactory.createEmptyBorder(9, 9, 9, 9));
        JLabel name = new JLabel(label);
        name.setLabelFor(line);
        all.add(name, BorderLayout.NORTH);
        all.add(line, BorderLayout.CENTER);
        all.add(buttons(done, () -> answer.accept(null)), BorderLayout.SOUTH);
        first(all, line);
        return all;
    }

    private JComponent build(Runnable done, Runnable cancel) {
        JPanel top = new JPanel(new GridBagLayout());
        JTextField name = text(top, "Name", done);
        password(top, done);
        text(top, "Topic", done);
        Question.Field d = fields.get("Description");
        JTextArea area = new JTextArea(d.value(), 4, 20);
        area.setFont(name.getFont());
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        area.setToolTipText("BB code such as [b]bold[/b] works here");
        area.setFocusTraversalKeys(java.awt.KeyboardFocusManager.FORWARD_TRAVERSAL_KEYS, null); // Tab goes on
        area.setFocusTraversalKeys(java.awt.KeyboardFocusManager.BACKWARD_TRAVERSAL_KEYS, null);
        values.put(d.label(), area::getText);
        row(top, new JLabel("Description:"), new JScrollPane(area), 1);

        JTabbedPane tabs = new JTabbedPane();
        JPanel right = new JPanel(new GridBagLayout());
        row(right, null, group("Sort This Channel After:", sort()), 0);
        row(right, null, group("Moderation", moderation()), 0);
        tabs.addTab("Standard", page(group("Channel Type", type()), right));
        if (fields.keySet().stream().anyMatch(l -> l.startsWith(Room.NEEDED))) {
            JPanel powers = new JPanel(new GridBagLayout());
            fields.keySet().stream().filter(l -> l.startsWith(Room.NEEDED) && !l.equals(Room.TALK)).sorted().forEach(l -> row(powers, new JLabel(l.substring(Room.NEEDED.length()) + ":"), number(l), 0));
            tabs.addTab("Permissions", page(group("Regular Needed Powers", powers)));
        }
        tabs.addTab("Advanced", page(group("Max Users", most()), new JPanel()));

        JPanel all = new JPanel(new BorderLayout(0, 6));
        all.setBorder(BorderFactory.createEmptyBorder(9, 9, 9, 9));
        all.add(top, BorderLayout.CENTER);
        JPanel south = new JPanel(new BorderLayout(0, 8));
        tabs.setPreferredSize(new java.awt.Dimension(420, 215));
        south.add(tabs, BorderLayout.CENTER);
        south.add(buttons(done, cancel), BorderLayout.SOUTH);
        all.add(south, BorderLayout.SOUTH);
        first(all, name);
        return all;
    }

    private JTextField text(JPanel into, String label, Runnable done) {
        JTextField line = new JTextField(fields.get(label).value());
        line.addActionListener(e -> done.run());
        values.put(label, line::getText);
        row(into, new JLabel(label + ":"), line, 0);
        return line;
    }

    /** As in TeamSpeak: dots if there is one, and emptying the line takes it away. */
    private void password(JPanel into, Runnable done) {
        boolean has = fields.containsKey(Room.LOCKED);
        JPasswordField line = new JPasswordField(has ? SAME : "");
        line.addActionListener(e -> done.run());
        line.setToolTipText("Encrypts the whole channel, also for the server");
        values.put(has ? Room.LOCKED : "Password", () -> {
            String now = new String(line.getPassword());
            return !has ? now : now.equals(SAME) ? "" : now.isEmpty() ? "-" : now.replace("\0", "");
        });
        row(into, new JLabel("Password:"), line, 0);
    }

    private JPanel type() {
        JPanel p = new JPanel(new GridBagLayout());
        Question.Field f = fields.get(Room.TYPE);
        ButtonGroup one = new ButtonGroup();
        for (String c : Room.TYPES) {
            JRadioButton b = new JRadioButton(c, c.equals(f == null ? Room.TYPES.get(0) : f.value()));
            b.setActionCommand(c);
            b.setEnabled(f != null || b.isSelected());
            one.add(b);
            row(p, null, b, 0);
        }
        values.put(Room.TYPE, () -> one.getSelection().getActionCommand());
        row(p, null, new JSeparator(), 0);
        row(p, null, box("Default Channel"), 0);
        return p;
    }

    private JPanel sort() {
        JPanel p = new JPanel(new GridBagLayout());
        Question.Field f = fields.get("Sort This Channel After");
        JComboBox<String> list = new JComboBox<>(f == null ? new String[0] : f.choices().toArray(String[]::new));
        list.setPrototypeDisplayValue("A channel with a name");
        list.setEnabled(f != null);
        if (f != null) {
            list.setSelectedItem(f.value());
            values.put(f.label(), () -> String.valueOf(list.getSelectedItem()));
        }
        row(p, null, list, 0);
        return p;
    }

    private JPanel moderation() {
        JPanel p = new JPanel(new GridBagLayout());
        row(p, null, box("Moderated"), 0);
        if (fields.containsKey(Room.TALK)) {
            row(p, new JLabel("Needed Talk Power:"), number(Room.TALK), 0);
        }
        return p;
    }

    private JPanel most() {
        JPanel p = new JPanel(new GridBagLayout());
        String now = fields.get(Room.MOST).value();
        JRadioButton all = new JRadioButton("Unlimited", now.isEmpty());
        JRadioButton some = new JRadioButton("Limited", !now.isEmpty());
        ButtonGroup one = new ButtonGroup();
        one.add(all);
        one.add(some);
        JSpinner number = spinner(now, 1);
        number.setEnabled(some.isSelected());
        some.addItemListener(e -> number.setEnabled(some.isSelected()));
        row(p, null, all, 0);
        row(p, some, number, 0);
        values.put(Room.MOST, () -> some.isSelected() ? value(number) : "");
        return p;
    }

    private JCheckBox box(String label) {
        Question.Field f = fields.get(label);
        JCheckBox box = new JCheckBox(label, f != null && !f.value().isEmpty());
        box.setEnabled(f != null);
        values.put(label, () -> box.isSelected() ? "yes" : "");
        return box;
    }

    private JSpinner number(String label) {
        JSpinner number = spinner(fields.get(label).value(), 0);
        values.put(label, () -> value(number));
        return number;
    }

    private static JPanel buttons(Runnable done, Runnable cancel) {
        JButton ok = new JButton("OK");
        ok.addActionListener(e -> done.run());
        JButton no = new JButton("Cancel");
        no.addActionListener(e -> cancel.run());
        JPanel p = new JPanel(new GridLayout(1, 2, 6, 0));
        p.add(ok);
        p.add(no);
        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        right.add(p);
        return right;
    }

    private static void first(JComponent all, JComponent line) {
        all.addHierarchyListener(e -> {
            if ((e.getChangeFlags() & java.awt.event.HierarchyEvent.SHOWING_CHANGED) != 0 && all.isShowing()) {
                line.requestFocusInWindow();
            }
        });
    }

    /** Groups side by side at the top of a tab. */
    private static JPanel page(JComponent... groups) {
        JPanel side = new JPanel(new GridLayout(1, groups.length, 8, 0));
        side.setOpaque(false);
        for (JComponent g : groups) {
            g.setOpaque(false);
            side.add(g);
        }
        JPanel page = new JPanel(new BorderLayout());
        page.setOpaque(false);
        page.setBorder(BorderFactory.createEmptyBorder(10, 8, 8, 8));
        page.add(side, BorderLayout.NORTH);
        return page;
    }

    /** The title stands above the frame. */
    private static JPanel group(String title, JPanel inside) {
        JPanel p = new JPanel(new BorderLayout(0, 3));
        p.setOpaque(false);
        p.add(new JLabel(title), BorderLayout.NORTH);
        inside.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(Look.line()), BorderFactory.createEmptyBorder(6, 6, 6, 6)));
        p.add(inside, BorderLayout.CENTER);
        return p;
    }

    private static JSpinner spinner(String value, int least) {
        return new JSpinner(new SpinnerNumberModel(Math.clamp(value.matches("\\d{1,5}") ? Integer.parseInt(value) : least, least, 9999), least, 9999, 1));
    }

    private static String value(JSpinner s) {
        try {
            s.commitEdit(); // what is typed counts too
        } catch (java.text.ParseException e) {
            // the last good one
        }
        return String.valueOf(s.getValue());
    }

    /** The name on the left, or nothing and the control over the whole width. */
    private static void row(JPanel into, JComponent name, JComponent control, double high) {
        GridBagConstraints c = new GridBagConstraints();
        c.gridy = into.getComponentCount();
        c.insets = new Insets(2, 3, 2, 3);
        c.anchor = high > 0 ? GridBagConstraints.NORTHWEST : GridBagConstraints.WEST;
        if (name != null) {
            into.add(name, c);
        }
        c.gridx = name == null ? 0 : 1;
        c.gridwidth = name == null ? 2 : 1;
        c.weightx = 1;
        c.weighty = high;
        c.fill = high > 0 ? GridBagConstraints.BOTH : GridBagConstraints.HORIZONTAL;
        into.add(control, c);
    }
}
