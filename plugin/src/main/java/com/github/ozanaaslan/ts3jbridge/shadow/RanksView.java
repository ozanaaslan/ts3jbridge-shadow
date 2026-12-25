package com.github.ozanaaslan.ts3jbridge.shadow;

import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.EventQueue;
import java.awt.FlowLayout;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Image;
import java.awt.Insets;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntConsumer;
import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.DefaultListModel;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.ListCellRenderer;
import javax.swing.ListSelectionModel;
import javax.swing.Scrollable;
import javax.swing.SwingUtilities;

/**
 * The window for groups, their members and permissions. The server says what counts and why, so nothing of its rules is
 * here. On Swing's thread, except for the methods that say otherwise.
 */
final class RanksView extends JPanel {

    private static final long serialVersionUID = 1L;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());
    private static final double ROUND = 12;
    private static final Color[] COLORS = {new Color(0x3b82d6), new Color(0x2f9e6e), new Color(0x8b62d9), new Color(0xd2577a), new Color(0x1c9aa8), new Color(0xc26a35), new Color(0x5a6fd8)};
    private static final int[] MINUTES = {0, 60, 1440, 10_080, 43_200};
    private static final Map<String, String> PARTS = Map.of("voice", "Voice", "chat", "Chat", "files", "Files", "channel", "Channels", "member", "People", "quiet", "Quiet", "group", "Groups",
            "server", "Server", "web", "Web panel", "bot", "Bots");

    /** To the room, from any thread. */
    interface Desk {
        void tell(Object... pairs);

        void ask(String text, String yes, Runnable then);

        /** The avatar of somebody who is here, or null. */
        java.nio.file.Path picture(String member);

        /** The icon of a group, or null. */
        java.nio.file.Path icon(int group);

        /** A new icon for a group; without a picture the user chooses a file. */
        void chooseIcon(int group);
    }

    /** A line on the left. */
    private record Entry(int group, String member, String name, String more, boolean here, Color color) {}

    private record Held(int id, long until) {}

    private record Member(String id, String name, String teamSpeak, boolean here, long seen, int rank, List<Held> groups) {}

    private record Place(int id, String name) {
        @Override
        public String toString() {
            return name;
        }
    }

    private final transient Desk desk;
    private transient Room.State state;
    private transient List<Member> members = List.of();
    private boolean people;
    private int group;
    private String member = "";
    private boolean filling;
    private transient List<Object> shownHead = List.of();
    private final transient Map<java.nio.file.Path, Image> pictures = new java.util.HashMap<>();

    private transient Map<String, Object> shown = Map.of();
    private final Tabs tabs = new Tabs();
    private final JTextField search = new Hinted("Search people");
    private final JTextField filter = new Hinted("Search permissions");
    private final DefaultListModel<Entry> entries = new DefaultListModel<>();
    private final JList<Entry> list = new JList<>(entries);
    private final Look.Flat fresh = new Look.Flat("+  New group", false, () -> create(false));
    private final Look.Flat freshChannel = new Look.Flat("+  For channels", false, () -> create(true));
    private final JPanel head = new JPanel();
    private final JComboBox<Place> place = new Look.Choice<>();
    private final JComboBox<String> time = new Look.Choice<>("for ever", "for an hour", "for a day", "for a week", "for 30 days");
    private final JPanel howLong = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0)); // groups have theirs for ever
    private final JPanel rows = new Rows();
    private final JTextField other = new Hinted("Another one, such as chat.* or a name that a bot uses");
    private final JLabel hint = new JLabel(" ");

    /** A list as wide as its scroll pane. */
    private static final class Rows extends JPanel implements Scrollable {
        private static final long serialVersionUID = 1L;

        Rows() {
            setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
            setOpaque(false);
        }

        @Override
        public Dimension getPreferredScrollableViewportSize() {
            return getPreferredSize();
        }

        @Override
        public int getScrollableUnitIncrement(java.awt.Rectangle seen, int orientation, int direction) {
            return 20;
        }

        @Override
        public int getScrollableBlockIncrement(java.awt.Rectangle seen, int orientation, int direction) {
            return seen.height - 30;
        }

        @Override
        public boolean getScrollableTracksViewportWidth() {
            return true;
        }

        @Override
        public boolean getScrollableTracksViewportHeight() {
            return false;
        }
    }

    /** Forbidden, not set, allowed. */
    static final class Switch extends JComponent {
        private static final long serialVersionUID = 1L;
        private static final int WIDE = 26;
        private static final Color YES = new Color(0x2e9e5b);
        private static final Color NO = new Color(0xcf4a43);
        private int value; // -1, 0, 1
        private int over = -2;
        private final String name;
        private final transient IntConsumer action;

        Switch(String name, int value, boolean enabled, IntConsumer action) {
            this.value = value;
            this.action = action;
            setEnabled(enabled);
            setFocusable(enabled);
            setToolTipText("Forbidden, not set, allowed");
            this.name = name;
            Dimension d = new Dimension(3 * WIDE + 2, 22);
            setPreferredSize(d);
            setMinimumSize(d);
            setMaximumSize(d);
            if (!enabled) {
                return;
            }
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            MouseAdapter mouse = new MouseAdapter() {
                @Override
                public void mousePressed(MouseEvent e) {
                    requestFocusInWindow();
                    choose(at(e));
                }

                @Override
                public void mouseMoved(MouseEvent e) {
                    over = at(e);
                    repaint();
                }

                @Override
                public void mouseExited(MouseEvent e) {
                    over = -2;
                    repaint();
                }
            };
            addMouseListener(mouse);
            addMouseMotionListener(mouse);
            addKeyListener(new KeyAdapter() {
                @Override
                public void keyPressed(KeyEvent e) {
                    if (e.getKeyCode() == KeyEvent.VK_LEFT || e.getKeyCode() == KeyEvent.VK_RIGHT) {
                        choose(Math.clamp(Switch.this.value + (e.getKeyCode() == KeyEvent.VK_LEFT ? -1L : 1L), -1, 1));
                    }
                }
            });
            addFocusListener(new FocusAdapter() {
                @Override
                public void focusGained(FocusEvent e) {
                    repaint();
                }

                @Override
                public void focusLost(FocusEvent e) {
                    repaint();
                }
            });
        }

        @Override
        public AccessibleContext getAccessibleContext() {
            if (accessibleContext == null) {
                accessibleContext = new AccessibleJComponent() {
                    private static final long serialVersionUID = 1L;

                    @Override
                    public String getAccessibleName() {
                        return name + ": " + (value < 0 ? "forbidden" : value > 0 ? "allowed" : "not set");
                    }

                    @Override
                    public AccessibleRole getAccessibleRole() {
                        return AccessibleRole.SLIDER;
                    }
                };
            }
            return accessibleContext;
        }

        private static int at(MouseEvent e) {
            return Math.clamp((e.getX() - 1) / WIDE, 0, 2) - 1;
        }

        private void choose(int now) {
            if (now != value) {
                value = now;
                repaint();
                action.accept(now);
            }
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = Look.smooth(g);
            int h = getHeight();
            g2.setColor(Look.mix(Look.card(), Look.text(), Look.dark() ? 0.10 : 0.07));
            g2.fill(Look.round(0, 0, getWidth(), h, h));
            for (int i = -1; i <= 1; i++) {
                int x = 1 + (i + 1) * WIDE;
                boolean on = i == value;
                if (on || i == over) {
                    Color fill = !on ? Look.mix(Look.card(), Look.text(), 0.16) : i == 0 ? Look.dark() ? Look.mix(Look.card(), Look.text(), 0.3) : Color.WHITE : i > 0 ? YES : NO;
                    g2.setColor(isEnabled() || i == 0 ? fill : Look.mix(fill, Look.card(), 0.35));
                    g2.fill(Look.round(x + 1, 2, WIDE - 2, h - 4, h - 4));
                }
                g2.setColor(on && i != 0 ? Color.WHITE : on ? Look.text() : Look.mix(Look.card(), Look.text(), isEnabled() ? 0.5 : 0.25));
                g2.setStroke(new BasicStroke(1.7f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                int m = x + WIDE / 2;
                int y = h / 2;
                if (i < 0) {
                    g2.drawLine(m - 3, y - 3, m + 3, y + 3);
                    g2.drawLine(m - 3, y + 3, m + 3, y - 3);
                } else if (i == 0) {
                    g2.drawLine(m - 3, y, m + 3, y);
                } else {
                    g2.drawPolyline(new int[] {m - 4, m - 1, m + 4}, new int[] {y, y + 3, y - 3}, 3);
                }
            }
            if (isFocusOwner() || Look.plain()) {
                Look.ring(g2, this, isFocusOwner() ? Look.highlight() : Look.line(), 1.6, h);
            }
            g2.dispose();
        }
    }

    // ---- shapes

    /** Groups or people. */
    private final class Tabs extends JComponent {
        private static final long serialVersionUID = 1L;
        private static final String[] NAMES = {"Groups", "People"};

        Tabs() {
            setPreferredSize(new Dimension(100, 32));
            setFocusable(true);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addMouseListener(new MouseAdapter() {
                @Override
                public void mousePressed(MouseEvent e) {
                    requestFocusInWindow();
                    side(e.getX() > getWidth() / 2);
                }
            });
            addKeyListener(new KeyAdapter() {
                @Override
                public void keyPressed(KeyEvent e) {
                    if (e.getKeyCode() == KeyEvent.VK_LEFT || e.getKeyCode() == KeyEvent.VK_RIGHT) {
                        side(e.getKeyCode() == KeyEvent.VK_RIGHT);
                    }
                }
            });
            addFocusListener(new FocusAdapter() {
                @Override
                public void focusGained(FocusEvent e) {
                    repaint();
                }

                @Override
                public void focusLost(FocusEvent e) {
                    repaint();
                }
            });
        }

        @Override
        public AccessibleContext getAccessibleContext() {
            if (accessibleContext == null) {
                accessibleContext = new AccessibleJComponent() {
                    private static final long serialVersionUID = 1L;

                    @Override
                    public String getAccessibleName() {
                        return "Show " + NAMES[people ? 1 : 0].toLowerCase(java.util.Locale.ROOT);
                    }

                    @Override
                    public AccessibleRole getAccessibleRole() {
                        return AccessibleRole.PAGE_TAB_LIST;
                    }
                };
            }
            return accessibleContext;
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = Look.smooth(g);
            int h = getHeight();
            int half = getWidth() / 2;
            g2.setColor(Look.mix(Look.background(), Look.text(), 0.09));
            g2.fill(Look.round(0, 0, getWidth(), h, ROUND));
            g2.setColor(Look.dark() ? Look.mix(Look.background(), Look.text(), 0.24) : Color.WHITE);
            g2.fill(Look.round((people ? half : 0) + 3, 3, half - 6, h - 6, ROUND - 4));
            for (int i = 0; i < 2; i++) {
                boolean on = people == (i == 1);
                g2.setFont(on ? Look.bold(this) : getFont());
                g2.setColor(on ? Look.text() : Look.quiet());
                java.awt.FontMetrics m = g2.getFontMetrics();
                g2.drawString(NAMES[i], i * half + (half - m.stringWidth(NAMES[i])) / 2, (h - m.getHeight()) / 2 + m.getAscent());
            }
            if (isFocusOwner()) {
                Look.ring(g2, this, Look.highlight(), 1.6, ROUND);
            }
            g2.dispose();
        }
    }

    /** A text field that says what it is for while it is empty. */
    private static final class Hinted extends JTextField {
        private static final long serialVersionUID = 1L;
        private final String text;

        Hinted(String text) {
            super(12);
            this.text = text;
            setBorder(new Look.FieldBorder());
            getAccessibleContext().setAccessibleName(text);
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            if (getText().isEmpty()) {
                Graphics2D g2 = Look.smooth(g);
                g2.setFont(getFont());
                g2.setColor(Look.mix(getBackground(), getForeground(), 0.5));
                java.awt.FontMetrics m = g2.getFontMetrics();
                g2.drawString(text, getInsets().left, (getHeight() - m.getHeight()) / 2 + m.getAscent());
                g2.dispose();
            }
        }
    }

    /** A group somebody has or may get, to click on and off. */
    private static final class Chip extends javax.swing.JToggleButton {
        private static final long serialVersionUID = 1L;
        private final Color color;

        Chip(String text, boolean on, Color color) {
            super(text, on);
            this.color = color;
            setContentAreaFilled(false);
            setFocusPainted(false);
            setOpaque(false);
            setRolloverEnabled(true);
            setForeground(Look.text());
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        }

        @Override
        public void updateUI() {
            setUI(new javax.swing.plaf.basic.BasicToggleButtonUI());
            setBorder(BorderFactory.createEmptyBorder(5, 28, 5, 13));
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = Look.smooth(g);
            int h = getHeight();
            boolean on = isSelected();
            Color fill = on ? Look.mix(Look.card(), color, Look.dark() ? 0.32 : 0.18) : Look.card();
            g2.setColor(getModel().isRollover() && isEnabled() ? Look.mix(fill, Look.text(), 0.06) : fill);
            g2.fill(Look.round(0.5, 0.5, getWidth() - 1, h - 1, h));
            Look.ring(g2, this, isFocusOwner() ? Look.highlight() : on ? color : Look.line(), isFocusOwner() ? 1.8 : 1.2, h);
            g2.setColor(on ? color : Look.mix(Look.card(), Look.text(), 0.35));
            int y = h / 2;
            g2.setStroke(new BasicStroke(1.9f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            if (on) {
                g2.drawPolyline(new int[] {12, 15, 21}, new int[] {y, y + 3, y - 4}, 3);
            } else {
                g2.drawLine(12, y, 20, y);
                g2.drawLine(16, y - 4, 16, y + 4);
            }
            g2.dispose();
            super.paintComponent(g);
        }
    }

    /** The highest is gold, everybody is grey, the others have a colour of their own. */
    private Color color(Room.Group g) {
        if (g == null || g.everybody()) {
            return new Color(0x7d8590);
        }
        return !g.channel() && state.groups().stream().allMatch(x -> x.channel() || x.rank() <= g.rank()) ? new Color(0xd9942b) : COLORS[state.groups().stream().map(Room.Group::id).sorted().toList().indexOf(g.id()) % COLORS.length];
    }

    private static Color color(String member) {
        return COLORS[Math.floorMod(member.hashCode(), COLORS.length)];
    }

    private Image picture(java.nio.file.Path file) {
        if (file == null) {
            return null;
        }
        return pictures.computeIfAbsent(file, f -> {
            Image i = new javax.swing.ImageIcon(f.toString()).getImage();
            return i.getWidth(null) > 0 ? i : new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        });
    }

    RanksView(Desk desk, Room.State state, String who) {
        super(new BorderLayout(18, 0));
        this.desk = desk;
        this.state = state;
        people = !who.isEmpty();
        member = who;
        setBackground(Look.background());
        setBorder(BorderFactory.createEmptyBorder(16, 16, 16, 16));

        JPanel left = clear(new BorderLayout(0, 10));
        left.setPreferredSize(new Dimension(236, 10));
        JPanel above = clear(new BorderLayout(0, 10));
        above.add(tabs, BorderLayout.NORTH);
        above.add(search, BorderLayout.SOUTH);
        search.addActionListener(e -> desk.tell("t", "members", "search", search.getText().strip()));
        left.add(above, BorderLayout.NORTH);
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setCellRenderer(new Cell());
        list.setOpaque(false);
        list.setBackground(new Color(0, 0, 0, 0));
        list.setFixedCellHeight(50);
        list.getAccessibleContext().setAccessibleName("Groups or people");
        list.addListSelectionListener(e -> {
            if (!filling && !e.getValueIsAdjusting() && list.getSelectedValue() != null) {
                group = list.getSelectedValue().group;
                member = list.getSelectedValue().member;
                selected();
            }
        });
        left.add(scroll(list), BorderLayout.CENTER);
        JPanel both = clear(new java.awt.GridLayout(1, 2, 6, 0));
        freshChannel.setToolTipText("A group that people have in one channel only, such as somebody who looks after it");
        both.add(fresh);
        both.add(freshChannel);
        left.add(both, BorderLayout.SOUTH);
        add(left, BorderLayout.WEST);

        JPanel right = clear(new BorderLayout(0, 12));
        JPanel top = clear(new BorderLayout(0, 14));
        head.setOpaque(false);
        head.setLayout(new BoxLayout(head, BoxLayout.Y_AXIS));
        top.add(head, BorderLayout.NORTH);
        JPanel where = clear(new FlowLayout(FlowLayout.LEFT, 0, 0));
                where.add(place);
        where.add(Box.createHorizontalStrut(12));
        howLong.setOpaque(false);
        howLong.add(quiet("Give  "));
        howLong.add(time);
        where.add(howLong);
        place.getAccessibleContext().setAccessibleName("Where the permissions count");
        place.setToolTipText("Where the permissions count; what you set for a channel counts below it too");
        time.getAccessibleContext().setAccessibleName("How long what you set counts");
        time.setToolTipText("How long the groups and permissions count that you give now");
        place.addActionListener(e -> {
            if (!filling) {
                inspect();
            }
        });
        JPanel bar = clear(new BorderLayout(12, 0));
        bar.add(filter, BorderLayout.CENTER);
        bar.add(where, BorderLayout.EAST);
        filter.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            @Override
            public void insertUpdate(javax.swing.event.DocumentEvent e) {
                rows();
            }

            @Override
            public void removeUpdate(javax.swing.event.DocumentEvent e) {
                rows();
            }

            @Override
            public void changedUpdate(javax.swing.event.DocumentEvent e) { }
        });
        top.add(bar, BorderLayout.SOUTH);
        right.add(top, BorderLayout.NORTH);
        right.add(scroll(rows), BorderLayout.CENTER);
        JPanel more = clear(new BorderLayout(8, 6));
        more.add(other, BorderLayout.CENTER);
        other.addActionListener(e -> another(""));
        JPanel two = clear(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        two.add(new Look.Flat("Allow", false, () -> another("")));
        two.add(new Look.Flat("Forbid", false, () -> another("-")));
        more.add(two, BorderLayout.EAST);
        hint.setFont(Look.small(hint));
        hint.setForeground(Look.quiet());
        more.add(hint, BorderLayout.SOUTH);
        right.add(more, BorderLayout.SOUTH);
        add(right, BorderLayout.CENTER);
        group = state.groups().isEmpty() ? 0 : state.groups().get(0).id();
        places();
        side(people);
    }

    // ---- pieces

    private static JPanel clear(java.awt.LayoutManager layout) {
        JPanel p = new JPanel(layout);
        p.setOpaque(false);
        return p;
    }

    private static JLabel quiet(String text) {
        JLabel l = new JLabel(text);
        l.setForeground(Look.quiet());
        return l;
    }

    private static JTextField line(String text, int columns) {
        JTextField f = new JTextField(text, columns);
        f.setBorder(new Look.FieldBorder());
        return f;
    }

    private static JScrollPane scroll(JComponent c) {
        JScrollPane s = new JScrollPane(c, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        s.setBorder(null);
        s.setViewportBorder(null);
        s.setOpaque(false);
        s.getViewport().setOpaque(false);
        Look.slimScrollBar(s.getVerticalScrollBar());
        return s;
    }

    /** An entry on the left: a picture, the name, and what belongs to it below. */
    private final class Cell extends JComponent implements ListCellRenderer<Entry> {
        private static final long serialVersionUID = 1L;
        private transient Entry entry;
        private boolean on;
        private boolean focus;

        @Override
        public Component getListCellRendererComponent(JList<? extends Entry> l, Entry e, int index, boolean selected, boolean focused) {
            entry = e;
            on = selected;
            focus = selected && l.isFocusOwner();
            setFont(l.getFont());
            return this;
        }

        @Override
        public AccessibleContext getAccessibleContext() {
            if (accessibleContext == null) {
                accessibleContext = new AccessibleJComponent() {
                    private static final long serialVersionUID = 1L;

                    @Override
                    public String getAccessibleName() {
                        return entry == null ? "" : entry.name + " " + entry.more;
                    }

                    @Override
                    public AccessibleRole getAccessibleRole() {
                        return AccessibleRole.LABEL;
                    }
                };
            }
            return accessibleContext;
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = Look.smooth(g);
            int h = getHeight();
            if (on) {
                g2.setColor(Look.card());
                g2.fill(Look.round(0.5, 2, getWidth() - 1, h - 4, ROUND));
                g2.setColor(focus ? Look.highlight() : Look.line());
                g2.setStroke(new BasicStroke(focus ? 1.6f : 1));
                g2.draw(Look.round(0.8, 2.3, getWidth() - 1.6, h - 4.6, ROUND));
            }
            java.awt.Composite old = g2.getComposite();
            if (!entry.here) {
                g2.setComposite(java.awt.AlphaComposite.getInstance(java.awt.AlphaComposite.SRC_OVER, 0.55f));
            }
            g2.setFont(getFont());
            boolean person = !entry.member.isEmpty();
            Look.badge(g2, 9, (h - 32) / 2.0, 32, entry.color, null, entry.name, person ? picture(desk.picture(entry.member)) : picture(desk.icon(entry.group)));
            g2.setComposite(old);
            if (person && entry.here) {
                g2.setColor(on ? Look.card() : Look.background());
                g2.fill(new java.awt.geom.Ellipse2D.Double(31, h / 2.0 + 6, 11, 11));
                g2.setColor(Switch.YES);
                g2.fill(new java.awt.geom.Ellipse2D.Double(33, h / 2.0 + 8, 7, 7));
            }
            g2.setFont(Look.bold(this));
            g2.setColor(entry.here ? Look.text() : Look.quiet());
            java.awt.FontMetrics m = g2.getFontMetrics();
            int room = getWidth() - 50 - 12;
            g2.drawString(SwingUtilities.layoutCompoundLabel(m, entry.name, null, 0, 0, 0, 0, new java.awt.Rectangle(0, 0, room, 20), new java.awt.Rectangle(), new java.awt.Rectangle(), 0),
                    50, h / 2 - 3);
            g2.setFont(Look.small(this));
            g2.setColor(Look.quiet());
            g2.drawString(entry.more, 50, h / 2 + 3 + g2.getFontMetrics().getAscent());
            g2.dispose();
        }
    }

    // ---- from the room, on any thread

    void state(Room.State now) {
        EventQueue.invokeLater(() -> {
            boolean same = now.groups().equals(state.groups()) && now.channels().equals(state.channels()) && now.people().keySet().equals(state.people().keySet());
            state = now;
            if (!same) {
                places();
                if (people) {
                    desk.tell("t", "members", "search", search.getText().strip());
                } else {
                    fill();
                }
                inspect();
            }
        });
    }

    /** Avatars or icons have come. */
    void pictures() {
        EventQueue.invokeLater(() -> {
            list.repaint();
            shownHead = List.of();
            head();
        });
    }

    void members(Map<String, Object> m) {
        List<Member> all = Json.maps(m, "members").stream().map(x -> new Member(Json.text(x, "member"), CallView.name(Json.text(x, "name")), Json.text(x, "teamSpeak"),
                Json.yes(x, "here"), Json.big(x, "seen"), Json.number(x, "rank"),
                Json.maps(x, "groups").stream().map(g -> new Held(Json.number(g, "id"), Json.big(g, "until"))).toList())).toList();
        EventQueue.invokeLater(() -> {
            members = all;
            fill();
        });
    }

    void inspected(Map<String, Object> m) {
        EventQueue.invokeLater(() -> {
            Place p = (Place) place.getSelectedItem();
            if (Json.number(m, "group") == (people ? 0 : group) && Json.text(m, "member").equals(people ? member : "") && p != null && p.id == Json.number(m, "channel")) {
                show(m);
            }
        });
    }

    // ---- the left side

    private void side(boolean now) {
        people = now;
        tabs.repaint();
        search.setVisible(now);
        howLong.setVisible(now);
        fresh.setVisible(!now && state.may("group.edit"));
        freshChannel.setVisible(fresh.isVisible());
        if (now) {
            desk.tell("t", "members", "search", search.getText().strip());
        }
        fill();
        selected();
    }

    private String groupName(int id) {
        return state.groups().stream().filter(g -> g.id() == id).map(Room.Group::name).findFirst().orElse("");
    }

    private void fill() {
        filling = true;
        entries.clear();
        if (people) {
            for (Member m : members) {
                Room.Group best = m.groups.stream().map(h -> state.groups().stream().filter(g -> g.id() == h.id).findFirst().orElse(null)).filter(Objects::nonNull)
                        .max(java.util.Comparator.comparingInt(Room.Group::rank)).orElse(null);
                entries.addElement(new Entry(0, m.id, m.name, best == null ? "No group" : best.name(), m.here, color(m.id)));
            }
        } else {
            state.groups().forEach(g -> entries.addElement(new Entry(g.id(), "", g.name(), (g.channel() ? "In channels   " : "") + "Rank " + g.rank() + (g.prefix().isEmpty() ? "" : "   " + g.prefix()), true, color(g))));
        }
        int at = -1;
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            at = people ? e.member.equals(member) ? i : at : e.group == group ? i : at;
        }
        filling = false;
        if (at < 0 && !entries.isEmpty()) {
            list.setSelectedIndex(0); // and shows it
        } else if (at >= 0) {
            filling = true;
            list.setSelectedIndex(at);
            list.ensureIndexIsVisible(at);
            filling = false;
            head();
        }
    }

    private void selected() {
        shownHead = List.of();
        shown = Map.of();
        head();
        inspect();
    }

    private void inspect() {
        Place p = (Place) place.getSelectedItem();
        if (p != null && (people ? !member.isEmpty() : group != 0)) {
            if (people) {
                desk.tell("t", "inspect", "member", member, "channel", p.id);
            } else {
                desk.tell("t", "inspect", "group", group, "channel", p.id);
            }
        }
    }

    private void places() {
        filling = true;
        Place old = (Place) place.getSelectedItem();
        place.removeAllItems();
        place.addItem(new Place(0, "The whole server"));
        places(0, "");
        for (int i = 0; i < place.getItemCount(); i++) {
            if (old != null && place.getItemAt(i).id == old.id) {
                place.setSelectedIndex(i);
            }
        }
        filling = false;
    }

    private void places(int parent, String before) {
        for (Room.Space c : state.channels()) {
            if (c.parent() == parent && before.length() < 40) {
                place.addItem(new Place(c.id(), before + c.title()));
                places(c.id(), before + "    ");
            }
        }
    }

    // ---- the right side

    private int minutes() {
        return MINUTES[Math.max(0, time.getSelectedIndex())];
    }

    /** The name, and what belongs to it. Only made anew if something is different, so that nobody loses what they are typing. */
    private void head() {
        Room.Group g = people ? null : state.groups().stream().filter(x -> x.id() == group).findFirst().orElse(null);
        Member m = !people ? null : members.stream().filter(x -> x.id.equals(member)).findFirst().orElse(null);
        List<Object> now = new ArrayList<>(List.of(state.groups()));
        now.add(g);
        now.add(m);
        if (now.equals(shownHead)) {
            return;
        }
        shownHead = now;
        head.removeAll();
        if (g != null) {
            group(g);
        } else if (m != null) {
            person(m);
        }
        head.revalidate();
        head.repaint();
    }

    private void title(JComponent badge, String name, String more, JComponent... buttons) {
        JPanel line = clear(new BorderLayout(12, 0));
        line.add(badge, BorderLayout.WEST);
        JPanel words = clear(new java.awt.GridLayout(2, 1));
        JLabel title = new JLabel(name);
        title.setFont(Look.bold(this).deriveFont(getFont().getSize2D() * 1.45f));
        title.setForeground(Look.text());
        words.add(title);
        words.add(quiet(more));
        line.add(words, BorderLayout.CENTER);
        JPanel all = clear(new GridBagLayout()); // in the middle of the height
        for (JComponent b : buttons) {
            all.add(b);
            all.add(Box.createHorizontalStrut(6));
        }
        line.add(all, BorderLayout.EAST);
        line.setAlignmentX(LEFT_ALIGNMENT);
        head.add(line);
        head.add(Box.createVerticalStrut(12));
    }

    private void group(Room.Group g) {
        List<JComponent> buttons = new ArrayList<>();
        if (g.give()) {
            buttons.add(new Look.Flat("Privilege key", false, () -> desk.tell("t", "keyMake", "group", g.id())));
        }
        JComponent badge = new Look.Badge(color(g), null, g.name(), picture(desk.icon(g.id())));
        if (g.edit()) {
            buttons.add(new Look.Flat("Upload icon", false, () -> desk.chooseIcon(g.id())));
            if (desk.icon(g.id()) != null) {
                buttons.add(new Look.Flat("Remove icon", false, () -> desk.tell("t", "groupIconDelete", "group", g.id())));
            }
        }
        boolean highest = !g.channel() && state.groups().stream().allMatch(x -> x.channel() || x.rank() <= g.rank());
        if (g.edit() && !g.everybody() && !highest) {
            buttons.add(new Look.Flat("Delete", false, () -> desk.ask("Delete the group \"" + g.name() + "\"? Its members lose it.", "Delete", () -> desk.tell("t", "groupDelete", "group", g.id()))));
        }
        String parentName = groupName(g.parent());
        title(badge, g.name(), g.everybody() ? "Everybody has what is allowed here" : (g.channel() ? "Only in the channels where somebody has it. Rank " : "Rank ") + g.rank() + (parentName.isEmpty() ? "" : ", and all that " + parentName + " may do"),
                buttons.toArray(JComponent[]::new));
        JTextField name = line(g.name(), 14);
        JTextField rank = line(String.valueOf(g.rank()), 4);
        JTextField prefix = line(g.prefix(), 8);
        JComboBox<Place> parent = new Look.Choice<>();
        parent.addItem(new Place(0, "nothing"));
        for (Room.Group x : state.groups()) {
            if (x.rank() < g.rank() && x.channel() == g.channel()) {
                parent.addItem(new Place(x.id(), x.name()));
                if (x.id() == g.parent()) {
                    parent.setSelectedIndex(parent.getItemCount() - 1);
                }
            }
        }
        Look.Flat save = new Look.Flat("Save", true, () -> {
            Place p = (Place) parent.getSelectedItem();
            desk.tell("t", "groupEdit", "group", g.id(), "name", name.getText(), "rank", rank.getText().strip().matches("\\d{1,4}") ? Integer.parseInt(rank.getText().strip()) : g.rank(),
                    "prefix", prefix.getText(), "parent", p == null ? 0 : p.id);
        });
        rank.setToolTipText("More is mightier. People manage only groups and people below their own rank.");
        prefix.setToolTipText("Shown before the names of the members, such as [Mod]");
        JPanel form = new Look.Card(new GridBagLayout());
        form.setBorder(BorderFactory.createEmptyBorder(10, 14, 10, 14));
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(0, 0, 3, 10);
        c.anchor = GridBagConstraints.WEST;
        c.fill = GridBagConstraints.HORIZONTAL;
        Object[] all = {"Name", name, "Rank", rank, "Prefix", prefix, "Inherits from", parent};
        for (int i = 0; i < all.length; i += 2) {
            JLabel l = quiet((String) all[i]);
            l.setLabelFor((Component) all[i + 1]);
            ((Component) all[i + 1]).setEnabled(g.edit() && !(g.everybody() && (all[i + 1] == rank || all[i + 1] == parent)));
            c.gridx = i / 2;
            c.gridy = 0;
            c.weightx = i == 0 ? 1 : 0;
            form.add(l, c);
            c.gridy = 1;
            form.add((Component) all[i + 1], c);
        }
        c.gridx = 4;
        c.insets = new Insets(0, 0, 0, 0);
        save.setEnabled(g.edit());
        form.add(save, c);
        form.setAlignmentX(LEFT_ALIGNMENT);
        head.add(form);
    }

    private void person(Member m) {
        title(new Look.Badge(color(m.id), null, m.name, picture(desk.picture(m.id))), m.name, m.here ? "Here now" : "Last here " + DAY.format(Instant.ofEpochMilli(m.seen)));
        JPanel all = clear(new FlowLayout(FlowLayout.LEFT, 0, 0));
        for (Room.Group g : state.groups()) {
            Held held = m.groups.stream().filter(h -> h.id == g.id()).findFirst().orElse(null);
            if (g.everybody() || !g.give() && held == null) {
                continue;
            }
            Chip box = new Chip(g.name() + (held != null && held.until > 0 ? "  until " + DAY.format(Instant.ofEpochMilli(held.until)) : ""), held != null, color(g));
            box.setEnabled(g.give());
            box.addActionListener(e -> {
                boolean on = box.isSelected();
                box.setSelected(!on); // until the server says so
                desk.tell("t", "group", "member", m.id, "group", g.id(), "on", on, "minutes", minutes());
                desk.tell("t", "members", "search", search.getText().strip());
            });
            all.add(box);
            all.add(Box.createHorizontalStrut(7));
        }
        all.setAlignmentX(LEFT_ALIGNMENT);
        head.add(all);
    }

    private void show(Map<String, Object> m) {
        if (m.equals(shown)) {
            return;
        }
        shown = m;
        boolean edit = Json.yes(m, "edit");
        List<String> elsewhere = Json.list(m, "elsewhere").stream().filter(x -> x instanceof Double)
                .flatMap(x -> state.channels().stream().filter(c -> c.id() == ((Double) x).intValue())).map(Room.Space::name).toList();
        hint.setText(!edit ? "You can only look at this: the rank is not below yours." : elsewhere.isEmpty() ? " " : "Also has permissions of its own in: " + String.join(", ", elsewhere));
        other.setEnabled(edit);
        rows();
    }

    /** One card for each part, with a switch for all of it at the top. */
    private void rows() {
        boolean edit = Json.yes(shown, "edit");
        String wanted = filter.getText().strip().toLowerCase(java.util.Locale.ROOT);
        rows.removeAll();
        Map<String, List<Map<String, Object>>> parts = new LinkedHashMap<>();
        Map<String, Map<String, Object>> whole = new java.util.HashMap<>();
        parts.put("", new ArrayList<>());
        List<Map<String, Object>> all = new ArrayList<>(Json.maps(shown, "rows"));
        all.sort(java.util.Comparator.comparing(r -> Json.text(r, "text").isEmpty())); // those of the server, in its order, then others
        for (Map<String, Object> r : all) {
            String node = Json.text(r, "node");
            String part = part(node);
            if (node.equals(first(node) + ".*") && PARTS.containsKey(first(node))) {
                whole.put(part, r);
            } else if (wanted.isEmpty() || node.contains(wanted) || Json.text(r, "text").toLowerCase(java.util.Locale.ROOT).contains(wanted) || part.toLowerCase(java.util.Locale.ROOT).contains(wanted)) {
                parts.computeIfAbsent(part, k -> new ArrayList<>()).add(r);
            }
        }
        if (!all.isEmpty() && parts.get("").isEmpty() && wanted.isEmpty()) {
            parts.get("").add(Map.of("node", "*"));
        }
        parts.forEach((part, in) -> {
            if (in.isEmpty()) {
                return;
            }
            JPanel card = new Look.Card(null);
            card.setLayout(new BoxLayout(card, BoxLayout.Y_AXIS));
            card.setBorder(BorderFactory.createEmptyBorder(4, 0, 4, 0));
            card.setAlignmentX(LEFT_ALIGNMENT);
            if (!part.isEmpty()) {
                String node = first(Json.text(in.get(0), "node")) + ".*";
                card.add(PARTS.containsValue(part) ? row(node, whole.getOrDefault(part, Map.of("node", node)), edit, part) : heading(part));
            }
            for (Map<String, Object> r : in) {
                card.add(row(Json.text(r, "node"), r, edit, ""));
            }
            rows.add(card);
            rows.add(Box.createVerticalStrut(10));
        });
        rows.revalidate();
        rows.repaint();
    }

    private JComponent heading(String text) {
        JLabel l = new JLabel(text);
        l.setFont(Look.bold(this));
        l.setForeground(Look.text());
        l.setBorder(BorderFactory.createEmptyBorder(7, 14, 7, 14));
        l.setAlignmentX(LEFT_ALIGNMENT);
        return l;
    }

    private static String first(String node) {
        return node.replaceAll("\\..*", "");
    }

    private static String part(String node) {
        return node.equals("*") ? "" : PARTS.getOrDefault(first(node), "Other");
    }

    /** @param heading the name of the part if this row stands for all of it, else empty */
    private JComponent row(String node, Map<String, Object> r, boolean edit, String heading) {
        String own = Json.text(r, "own");
        boolean all = !heading.isEmpty() || node.equals("*");
        String text = !heading.isEmpty() ? heading : !Json.text(r, "text").isEmpty() ? Json.text(r, "text") : node.equals("*") ? "Everything" : node;
        boolean yes = Json.yes(r, "yes");
        long until = Json.big(r, "until");
        String from = Json.text(r, "from");
        String why = all ? own.isEmpty() ? "" : own.equals("allow") ? "All allowed" : "All forbidden" : !own.isEmpty() ? yes ? "Allowed" : "Forbidden"
                : from.isEmpty() ? "Not allowed" : (yes ? "Allowed" : "Forbidden") + (from.equals("*") ? "" : " by " + CallView.name(from));
        why += until > 0 ? " until " + DAY.format(Instant.ofEpochMilli(until)) : "";
        JPanel line = new Line(!heading.isEmpty());
        line.setBorder(BorderFactory.createEmptyBorder(heading.isEmpty() ? 5 : 7, 14, heading.isEmpty() ? 5 : 8, 12));
        JLabel name = new JLabel(text);
        name.setForeground(all || yes ? Look.text() : Look.mix(Look.card(), Look.text(), 0.75));
        if (all) {
            name.setFont(Look.bold(this));
        }
        name.setToolTipText(node);
        line.add(name, BorderLayout.CENTER);
        JPanel end = clear(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        JLabel l = quiet(why);
        l.setFont(Look.small(this));
        boolean no = why.startsWith("Forbidden") || why.startsWith("All forbidden");
        l.setForeground(yes || why.startsWith("All allowed") ? Look.mix(Look.text(), Switch.YES, 0.7) : no ? Look.mix(Look.text(), Switch.NO, 0.75) : Look.quiet());
        l.setToolTipText(all ? null : Json.text(r, "because").isEmpty() ? "Nothing says anything about it, so it is not allowed." : "Because of " + Json.text(r, "because"));
        l.setBorder(BorderFactory.createEmptyBorder(3, 0, 3, 14));
        end.add(l);
        end.add(new Switch(all ? "All of " + text : text, own.isEmpty() ? 0 : own.equals("allow") ? 1 : -1, edit, now -> set((now < 0 ? "-" : "") + node, now != 0)));
        line.add(end, BorderLayout.EAST);
        line.setAlignmentX(LEFT_ALIGNMENT);
        line.setMaximumSize(new Dimension(Integer.MAX_VALUE, line.getPreferredSize().height));
        return line;
    }

    /** One permission; the first of a part has a line below it. */
    private static final class Line extends JPanel {
        private static final long serialVersionUID = 1L;
        private final boolean heading;

        Line(boolean heading) {
            super(new BorderLayout(10, 0));
            this.heading = heading;
            setOpaque(false);
        }

        @Override
        protected void paintComponent(Graphics g) {
            if (heading) {
                g.setColor(Look.line());
                g.fillRect(1, getHeight() - 1, getWidth() - 2, 1);
            }
        }
    }

    // ---- what the user changes

    private void set(String node, boolean on) {
        Place p = (Place) place.getSelectedItem();
        String full = (p == null || p.id == 0 ? "" : p.id + ":") + node;
        if (people) {
            desk.tell("t", "memberNode", "member", member, "node", full, "on", on, "minutes", minutes());
        } else {
            desk.tell("t", "groupNode", "group", group, "node", full, "on", on);
        }
        inspect();
    }

    private void another(String sign) {
        String node = other.getText().strip().toLowerCase(java.util.Locale.ROOT);
        if (!node.isEmpty() && other.isEnabled()) {
            other.setText("");
            set(sign + node, true);
        }
    }

    private void create(boolean channel) {
        for (int i = 1; ; i++) {
            String name = (channel ? "New channel group" : "New group") + (i == 1 ? "" : " " + i);
            if (state.groups().stream().noneMatch(g -> g.name().equalsIgnoreCase(name))) {
                desk.tell("t", "groupEdit", "name", name, "rank", 1, "channel", channel);
                return;
            }
        }
    }
}
