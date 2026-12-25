package org.yaonet.desktop;

import org.yaonet.core.Crypto;
import org.yaonet.core.ImApi;
import org.yaonet.core.Json;
import org.yaonet.core.OneAuth;
import org.yaonet.core.Session;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollBar;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** YAONET Chat 桌面端（Linux）。核心逻辑全在 org.yaonet.core，安卓壳可原样复用。 */
public final class Main {

    // 与网页端保持一致的 YAONET 配色
    static final Color BG = new Color(0xF4F7F5);
    static final Color PANEL = Color.WHITE;
    static final Color LINE = new Color(0xE4EAE6);
    static final Color TEXT = new Color(0x101A14);
    static final Color SUB = new Color(0x74857B);
    static final Color BRAND = new Color(0x136F4E);
    static final Color MINE = new Color(0xDCF3E8);
    static final Color DARK = new Color(0x0F3B2B);

    static final Font F = new Font("SansSerif", Font.PLAIN, 14);
    static final Font FB = new Font("SansSerif", Font.BOLD, 14);
    static final Font FS = new Font("SansSerif", Font.PLAIN, 12);

    public static void main(String[] args) throws Exception {
        try {
            UIManager.setLookAndFeel("javax.swing.plaf.nimbus.NimbusLookAndFeel");
        } catch (Exception ignored) {
        }
        final boolean demo = java.util.Arrays.asList(args).contains("--demo");

        SwingUtilities.invokeLater(() -> {
            Shell shell = new Shell(demo);
            shell.setVisible(true);
        });
    }

    /** 主窗口：未登录显示登录页，登录后切到双栏。 */
    static final class Shell extends JFrame {
        final JPanel root = new JPanel(new BorderLayout());
        Session session;
        ImApi api;
        MainView view;
        final boolean demo;

        Shell(boolean demo) {
            super("YAONET · Chat");
            this.demo = demo;
            setDefaultCloseOperation(EXIT_ON_CLOSE);
            setSize(1060, 720);
            setMinimumSize(new Dimension(720, 560));
            setContentPane(root);
            root.setBackground(BG);
            if (demo) {
                startDemo();
                return;
            }
            session = Session.load();
            if (session != null && !session.expired()) {
                boot();
            } else {
                showLogin();
            }
        }

        void showLogin() {
            root.removeAll();
            root.add(new LoginPanel(this), BorderLayout.CENTER);
            root.revalidate();
            root.repaint();
        }

        void startDemo() {
            session = new Session();
            session.username = "yaoyao";
            session.userId = "u_demo";
            session.accessToken = "demo";
            view = new MainView(this, true);
            root.removeAll();
            root.add(view, BorderLayout.CENTER);
            root.revalidate();
            view.fillDemo();
        }

        void boot() {
            try {
                Crypto.Identity dev = Crypto.loadOrCreateIdentity();
                api = new ImApi(session.accessToken, dev);
                Map<String, Object> me = api.me();
                Map<String, Object> u = ImApi.asMap(me.get("user"));
                session.username = Json.str(u.get("username"), session.username);
                session.userId = Json.str(u.get("id"), session.userId);
                Map<String, Object> prof = ImApi.asMap(me.get("profile"));
                session.displayName = Json.str(prof.get("nickname"), "");
                session.save();
                api.registerDevice();
                view = new MainView(this, false);
                root.removeAll();
                root.add(view, BorderLayout.CENTER);
                root.revalidate();
                view.refresh();
            } catch (Exception e) {
                showLogin();
                LoginPanel lp = (LoginPanel) root.getComponent(0);
                lp.fail("连接失败：" + e.getMessage());
            }
        }

        void logout() {
            Session.clear();
            session = null;
            api = null;
            showLogin();
        }
    }

    /** 登录页：一个按钮跳系统浏览器，回来自动进主界面。 */
    static final class LoginPanel extends JPanel {
        final Shell shell;
        final JLabel note = new JLabel(" ");
        final PillButton login = new PillButton("使用 YAONET 账号登录", BRAND);

        LoginPanel(Shell shell) {
            this.shell = shell;
            setLayout(new java.awt.GridBagLayout());
            setBackground(BG);

            JPanel card = new RoundPanel(Color.WHITE, 18);
            card.setLayout(new BoxLayout(card, BoxLayout.Y_AXIS));
            card.setBorder(new EmptyBorder(28, 34, 28, 34));
            card.setMaximumSize(new Dimension(420, 400));

            JLabel brand = new JLabel("YAONET");
            brand.setFont(new Font("SansSerif", Font.BOLD, 26));
            brand.setForeground(BRAND);
            brand.setAlignmentX(Component.LEFT_ALIGNMENT);

            JLabel title = new JLabel("登录到 YAONET Chat");
            title.setFont(new Font("SansSerif", Font.BOLD, 17));
            title.setForeground(TEXT);
            title.setAlignmentX(Component.LEFT_ALIGNMENT);

            JLabel sub = new JLabel("<html>将打开系统浏览器完成授权，<br>本机不保存密码。</html>");
            sub.setFont(FS);
            sub.setForeground(SUB);
            sub.setAlignmentX(Component.LEFT_ALIGNMENT);

            login.setAlignmentX(Component.LEFT_ALIGNMENT);
            login.onClick(this::doLogin);

            note.setFont(FS);
            note.setForeground(SUB);
            note.setAlignmentX(Component.LEFT_ALIGNMENT);

            card.add(brand);
            card.add(Box.createVerticalStrut(18));
            card.add(title);
            card.add(Box.createVerticalStrut(8));
            card.add(sub);
            card.add(Box.createVerticalStrut(22));
            card.add(login);
            card.add(Box.createVerticalStrut(14));
            card.add(note);
            add(card);
        }

        void fail(String msg) {
            note.setForeground(new Color(0xB3261E));
            note.setText(msg);
        }

        void doLogin() {
            note.setForeground(SUB);
            note.setText("已经打开浏览器，请在浏览器里完成授权…");
            new Thread(() -> {
                try {
                    OneAuth.Result r = OneAuth.login(OneAuth.systemBrowser(), 240);
                    Session s = new Session();
                    s.accessToken = r.accessToken;
                    s.expiresAt = r.expiresAt;
                    s.userId = Json.str(r.user.get("sub"), Json.str(r.user.get("id"), null));
                    s.username = Json.str(r.user.get("preferred_username"), Json.str(r.user.get("username"), ""));
                    s.displayName = Json.str(r.user.get("name"), "");
                    s.save();
                    SwingUtilities.invokeLater(() -> {
                        shell.session = s;
                        shell.boot();
                    });
                } catch (Exception e) {
                    SwingUtilities.invokeLater(() -> {
                        login.setEnabled(true);
                        fail("登录没完成：" + e.getMessage());
                    });
                }
            }, "one-login").start();
        }
    }

    /** 主界面：左列表 + 右聊天。 */
    static final class MainView extends JPanel {
        final Shell shell;
        final DefaultListModel<Map<String, Object>> model = new DefaultListModel<>();
        final JList<Map<String, Object>> list = new JList<>(model);
        final JPanel msgs = new JPanel();
        final JScrollPane msgScroll;
        final JLabel chatTitle = new JLabel("选择一个会话");
        final JLabel chatSub = new JLabel(" ");
        final JTextArea input = new JTextArea();
        final JLabel meLabel = new JLabel();
        final boolean demo;
        Map<String, Object> current;
        long lastSeq = 0;
        final Map<String, Long> epochOf = new LinkedHashMap<>();

        MainView(Shell shell, boolean demo) {
            this.shell = shell;
            this.demo = demo;
            setLayout(new BorderLayout());
            setBackground(BG);

            // ---- 左栏 ----
            JPanel left = new JPanel(new BorderLayout());
            left.setBackground(PANEL);
            left.setPreferredSize(new Dimension(320, 0));
            left.setBorder(BorderFactory.createMatteBorder(0, 0, 0, 1, LINE));

            JPanel lh = new JPanel(new BorderLayout());
            lh.setBackground(PANEL);
            lh.setBorder(new EmptyBorder(16, 16, 12, 16));
            JLabel brand = new JLabel("YAONET");
            brand.setFont(new Font("SansSerif", Font.BOLD, 20));
            brand.setForeground(BRAND);
            meLabel.setFont(FS);
            meLabel.setForeground(SUB);
            meLabel.setHorizontalAlignment(SwingConstants.RIGHT);
            lh.add(brand, BorderLayout.WEST);
            lh.add(meLabel, BorderLayout.EAST);

            JTextField search = new JTextField() {
                @Override
                protected void paintComponent(Graphics g) {
                    super.paintComponent(g);
                    if (getText().isEmpty()) {
                        Graphics2D g2 = (Graphics2D) g.create();
                        g2.setColor(SUB);
                        g2.setFont(FS);
                        g2.drawString("搜索会话", 13, getHeight() / 2 + 5);
                        g2.dispose();
                    }
                }
            };
            search.setFont(F);
            search.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(LINE, 1, true), new EmptyBorder(8, 12, 8, 12)));
            search.putClientProperty("JTextField.placeholderText", "搜索");
            JPanel sp = new JPanel(new BorderLayout());
            sp.setBackground(PANEL);
            sp.setBorder(new EmptyBorder(0, 16, 10, 16));
            sp.add(search, BorderLayout.CENTER);

            JPanel ltop = new JPanel(new BorderLayout());
            ltop.setBackground(PANEL);
            ltop.add(lh, BorderLayout.NORTH);
            ltop.add(sp, BorderLayout.SOUTH);
            left.add(ltop, BorderLayout.NORTH);

            list.setCellRenderer(new ConvRenderer());
            list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
            list.setFixedCellHeight(74);
            list.setBackground(PANEL);
            list.addListSelectionListener(e -> {
                if (!e.getValueIsAdjusting()) openConv(list.getSelectedValue());
            });
            JScrollPane lscroll = new JScrollPane(list);
            lscroll.setBorder(null);
            lscroll.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
            lscroll.getVerticalScrollBar().setUnitIncrement(16);
            left.add(lscroll, BorderLayout.CENTER);

            // ---- 右栏 ----
            JPanel right = new JPanel(new BorderLayout());
            right.setBackground(BG);

            JPanel header = new JPanel(new BorderLayout());
            header.setBackground(PANEL);
            header.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 1, 0, LINE),
                    new EmptyBorder(14, 20, 14, 20)));
            chatTitle.setFont(new Font("SansSerif", Font.BOLD, 16));
            chatTitle.setForeground(TEXT);
            chatSub.setFont(FS);
            chatSub.setForeground(SUB);
            JPanel ht = new JPanel();
            ht.setOpaque(false);
            ht.setLayout(new BoxLayout(ht, BoxLayout.Y_AXIS));
            ht.add(chatTitle);
            ht.add(Box.createVerticalStrut(3));
            ht.add(chatSub);
            header.add(ht, BorderLayout.WEST);
            right.add(header, BorderLayout.NORTH);

            msgs.setLayout(new BoxLayout(msgs, BoxLayout.Y_AXIS));
            msgs.setBackground(BG);
            msgs.setBorder(new EmptyBorder(16, 20, 16, 20));
            msgScroll = new JScrollPane(msgs);
            msgScroll.setBorder(null);
            msgScroll.getVerticalScrollBar().setUnitIncrement(18);
            JPanel msgWrap = new JPanel(new BorderLayout());
            msgWrap.setBackground(BG);
            msgWrap.add(msgScroll, BorderLayout.CENTER);
            right.add(msgWrap, BorderLayout.CENTER);

            // 输入区
            JPanel bottom = new JPanel(new BorderLayout(10, 0));
            bottom.setBackground(PANEL);
            bottom.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(1, 0, 0, 0, LINE),
                    new EmptyBorder(12, 20, 14, 20)));
            input.setFont(F);
            input.setLineWrap(true);
            input.setWrapStyleWord(true);
            input.setRows(1);
            input.setBorder(new EmptyBorder(9, 12, 9, 12));
            input.setBackground(new Color(0xF7FAF8));
            input.addKeyListener(new KeyAdapter() {
                @Override
                public void keyPressed(KeyEvent e) {
                    if (e.getKeyCode() == KeyEvent.VK_ENTER && !e.isShiftDown()) {
                        e.consume();
                        send();
                    }
                }
            });
            JScrollPane ip = new JScrollPane(input);
            ip.setBorder(BorderFactory.createLineBorder(LINE, 1, true));
            ip.setPreferredSize(new Dimension(0, 42));
            PillButton send = new PillButton("发送", BRAND);
            send.onClick(this::send);
            bottom.add(ip, BorderLayout.CENTER);
            bottom.add(send, BorderLayout.EAST);
            right.add(bottom, BorderLayout.SOUTH);

            add(left, BorderLayout.WEST);
            add(right, BorderLayout.CENTER);
        }

        void fillDemo() {
            meLabel.setText("@yaoyao");
            String[][] cs = {
                    {"YAONET 开发组", "姚姚：安卓壳 M1 的 APK 出来了，等你装", "dm"},
                    {"chat_a", "密钥轮换好了，重新打开会话再发", "dm"},
                    {"YAONET Chat 公告", "本周维护：周三 02:00 - 03:00", "group"},
            };
            for (String[] c : cs) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", "c_" + c[0].hashCode());
                m.put("title", c[0]);
                m.put("preview", c[1]);
                m.put("at", System.currentTimeMillis() - (long) (Math.random() * 7200000));
                m.put("epoch", 1L);
                m.put("unread", c[0].equals("chat_a") ? 2L : 0L);
                model.addElement(m);
            }
            Map<String, Object> first = model.get(0);
            list.setSelectedIndex(0);
            openConv(first);
            addBubble("安卓壳 M1 的 APK 出来了，等你装", false, System.currentTimeMillis() - 3600000);
            addBubble("装上了，闪一下就退", true, System.currentTimeMillis() - 3500000);
            addBubble("这次修好了 C++ 那边的 AES-IGE，应该能进主界面", false, System.currentTimeMillis() - 3400000);
            addBubble("那我把会话列表接上，直接读咱们自己的后端", true, System.currentTimeMillis() - 3300000);
            addBubble("好，先做 Linux 端，本地跑通再搬过去", false, System.currentTimeMillis() - 600000);
            scrollBottom();
        }

        void refresh() {
            new Thread(() -> {
                try {
                    List<Object> convs = shell.api.conversations();
                    List<Map<String, Object>> rows = new ArrayList<>();
                    for (Object o : convs) {
                        Map<String, Object> c = ImApi.asMap(o);
                        epochOf.put(Json.str(c.get("id"), ""), Json.num(c.get("epoch"), 1));
                        rows.add(decorate(c));
                    }
                    SwingUtilities.invokeLater(() -> {
                        model.clear();
                        for (Map<String, Object> r : rows) model.addElement(r);
                        meLabel.setText("@" + shell.session.username);
                        if (!model.isEmpty() && list.getSelectedIndex() < 0) list.setSelectedIndex(0);
                    });
                } catch (Exception e) {
                    SwingUtilities.invokeLater(() -> chatSub.setText("同步失败：" + e.getMessage()));
                }
            }, "refresh").start();
        }

        /** 把后端返回的会话行转成展示用的字段（含解开最后一条消息的预览）。 */
        Map<String, Object> decorate(Map<String, Object> c) {
            Map<String, Object> m = new LinkedHashMap<>(c);
            String id = Json.str(c.get("id"), "");
            long epoch = Json.num(c.get("last_epoch"), Json.num(c.get("epoch"), 1));
            String title = Json.str(c.get("title"), "");
            if (title.isEmpty()) {
                List<Object> mem = Json.arr(c.get("members"));
                for (Object o : mem) {
                    Map<String, Object> u = ImApi.asMap(o);
                    if (!Json.str(u.get("id"), "").equals(shell.session.userId)) {
                        String nick = Json.str(u.get("nickname"), "");
                        title = nick.isEmpty() ? Json.str(u.get("username"), "会话") : nick;
                        break;
                    }
                }
                if (title.isEmpty()) title = "会话";
            }
            m.put("title", title);
            String preview = null;
            if (shell.api != null) {
                try {
                    shell.api.envelopeOnly(id, epoch);
                    preview = shell.api.decryptText(id, epoch,
                            Json.str(c.get("last_body"), null), Json.str(c.get("last_iv"), null));
                } catch (Exception ignored) {
                }
            }
            m.put("preview", preview == null ? "🔒 已加密" : preview);
            m.put("at", Json.num(c.get("last_at"), Json.num(c.get("created_at"), 0)));
            m.put("epoch", epoch);
            long unread = Math.max(0, Json.num(c.get("last_seq"), 0) - Json.num(c.get("last_read_seq"), 0));
            m.put("unread", unread);
            return m;
        }

        void openConv(Map<String, Object> c) {
            if (c == null) return;
            current = c;
            String id = Json.str(c.get("id"), "");
            long epoch = Json.num(c.get("epoch"), 1);
            chatTitle.setText(Json.str(c.get("title"), "会话"));
            chatSub.setText("端到端加密 · 第 " + epoch + " 轮密钥");
            msgs.removeAll();
            msgs.revalidate();
            msgs.repaint();
            lastSeq = 0;
            if (demo) return;
            new Thread(() -> {
                try {
                    shell.api.envelopeOnly(id, epoch);
                    List<Object> list = shell.api.messages(id, 0);
                    List<Object[]> rows = new ArrayList<>();
                    for (Object o : list) {
                        Map<String, Object> mm = ImApi.asMap(o);
                        long ep = Json.num(mm.get("epoch"), 1);
                        shell.api.envelopeOnly(id, ep);
                        String text = shell.api.decryptText(id, ep,
                                Json.str(mm.get("body"), null), Json.str(mm.get("iv"), null));
                        rows.add(new Object[]{
                                text == null ? "🔒 这条解不开（可能是别的设备的密钥）" : text,
                                Json.str(mm.get("sender_id"), "").equals(shell.session.userId),
                                Json.num(mm.get("created_at"), 0),
                                Json.num(mm.get("seq"), 0)});
                    }
                    SwingUtilities.invokeLater(() -> {
                        for (Object[] r : rows) {
                            addBubble((String) r[0], (Boolean) r[1], (Long) r[2]);
                            lastSeq = Math.max(lastSeq, (Long) r[3]);
                        }
                        scrollBottom();
                    });
                    if (!rows.isEmpty()) shell.api.markRead(id, lastSeq);
                } catch (Exception e) {
                    SwingUtilities.invokeLater(() -> chatSub.setText("打开会话失败：" + e.getMessage()));
                }
            }, "open-conv").start();
        }

        void send() {
            String text = input.getText().trim();
            if (text.isEmpty() || current == null) return;
            input.setText("");
            addBubble(text, true, System.currentTimeMillis());
            scrollBottom();
            if (demo) return;
            String id = Json.str(current.get("id"), "");
            long epoch = Json.num(current.get("epoch"), 1);
            new Thread(() -> {
                try {
                    shell.api.sendText(id, epoch, text);
                } catch (Exception e) {
                    SwingUtilities.invokeLater(() -> addBubble("发送失败：" + e.getMessage(), true,
                            System.currentTimeMillis()));
                }
            }, "send").start();
        }

        void addBubble(String text, boolean mine, long at) {
            JPanel row = new JPanel(new BorderLayout()) {
                @Override
                public Dimension getMaximumSize() {
                    return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
                }
            };
            row.setOpaque(false);
            row.setBorder(new EmptyBorder(3, 0, 3, 0));
            Bubble b = new Bubble(text, mine, at);
            row.add(b, mine ? BorderLayout.EAST : BorderLayout.WEST);
            msgs.add(row);
            msgs.revalidate();
        }

        void scrollBottom() {
            SwingUtilities.invokeLater(() -> {
                JScrollBar sb = msgScroll.getVerticalScrollBar();
                sb.setValue(sb.getMaximum());
            });
        }
    }

    /** 圆角气泡：文本自动换行，时间在右下角，不随容器拉伸。 */
    static final class Bubble extends JPanel {
        Bubble(String text, boolean mine, long at) {
            super(new BorderLayout(0, 2));
            setOpaque(false);
            setBorder(new EmptyBorder(0, 0, 0, 0));
            putClientProperty("mine", mine);

            JTextArea t = new JTextArea(text);
            t.setEditable(false);
            t.setOpaque(false);
            t.setLineWrap(true);
            t.setWrapStyleWord(true);
            t.setFont(F);
            t.setForeground(TEXT);
            t.setBorder(new EmptyBorder(9, 13, 3, 13));

            int width = Math.min(520, Math.max(120, t.getFontMetrics(F).stringWidth(longest(text)) + 34));
            t.setSize(new Dimension(width, Short.MAX_VALUE));
            Dimension pref = t.getPreferredSize();
            t.setPreferredSize(new Dimension(width, pref.height));

            JLabel time = new JLabel(new SimpleDateFormat("HH:mm").format(new Date(at)),
                    SwingConstants.RIGHT);
            time.setFont(new Font("SansSerif", Font.PLAIN, 11));
            time.setForeground(new Color(0x8FA79A));
            time.setBorder(new EmptyBorder(0, 0, 6, 12));

            add(t, BorderLayout.CENTER);
            add(time, BorderLayout.SOUTH);
        }

        @Override
        public Dimension getMaximumSize() {
            return getPreferredSize();
        }

        static String longest(String s) {
            String best = "";
            for (String line : s.split("\n")) if (line.length() > best.length()) best = line;
            return best.length() > 34 ? best.substring(0, 34) : best;
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            boolean mine = Boolean.TRUE.equals(getClientProperty("mine"));
            g2.setColor(mine ? MINE : Color.WHITE);
            g2.fillRoundRect(0, 0, getWidth(), getHeight(), 16, 16);
            if (!mine) {
                g2.setColor(LINE);
                g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 16, 16);
            }
            g2.dispose();
            super.paintComponent(g);
        }
    }


    /** 自绘圆角主按钮：Nimbus 会吞掉前景色，干脆自己画。 */
    static final class PillButton extends JComponent {
        private final String label;
        private final Color bg;
        private boolean hover;

        PillButton(String label, Color bg) {
            this.label = label;
            this.bg = bg;
            setFont(FB);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setFocusable(true);
            java.awt.FontMetrics fm = getFontMetrics(FB);
            int w = fm.stringWidth(label) + 44;
            setPreferredSize(new Dimension(w, 40));
            setMinimumSize(new Dimension(w, 40));
            setMaximumSize(new Dimension(w, 40));
            addMouseListener(new MouseAdapter() {
                @Override
                public void mouseEntered(MouseEvent e) { hover = true; repaint(); }

                @Override
                public void mouseExited(MouseEvent e) { hover = false; repaint(); }

                @Override
                public void mouseClicked(MouseEvent e) { fire(); }
            });
        }

        final java.util.List<Runnable> listeners = new java.util.ArrayList<>();

        void onClick(Runnable r) { listeners.add(r); }

        void fire() {
            for (Runnable r : listeners) r.run();
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(hover ? bg.brighter() : bg);
            g2.fillRoundRect(0, 0, getWidth(), getHeight(), 12, 12);
            g2.setColor(Color.WHITE);
            g2.setFont(FB);
            java.awt.FontMetrics fm = g2.getFontMetrics();
            g2.drawString(label, (getWidth() - fm.stringWidth(label)) / 2,
                    (getHeight() + fm.getAscent() - fm.getDescent()) / 2);
            g2.dispose();
        }
    }

    static final class RoundPanel extends JPanel {
        private final Color fill;
        private final int r;

        RoundPanel(Color fill, int r) {
            this.fill = fill;
            this.r = r;
            setOpaque(false);
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(fill);
            g2.fillRoundRect(0, 0, getWidth(), getHeight(), r, r);
            g2.dispose();
            super.paintComponent(g);
        }
    }

    /** 会话行：头像 + 名字 + 预览 + 时间 + 未读。 */
    static final class ConvRenderer extends DefaultListCellRenderer {
        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                                                      boolean selected, boolean focus) {
            Map<String, Object> c = ImApi.asMap(value);
            JPanel p = new JPanel(new BorderLayout(12, 0));
            p.setBackground(selected ? new Color(0xEDF5F1) : PANEL);
            p.setBorder(new EmptyBorder(12, 14, 12, 14));

            String title = Json.str(c.get("title"), "会话");
            String shown = title.length() > 10 ? title.substring(0, 10) + "…" : title;
            Avatar av = new Avatar(title);
            p.add(av, BorderLayout.WEST);

            JPanel mid = new JPanel();
            mid.setOpaque(false);
            mid.setLayout(new BoxLayout(mid, BoxLayout.Y_AXIS));
            JLabel n = new JLabel(shown);
            n.setFont(FB);
            n.setForeground(TEXT);
            n.setAlignmentX(Component.LEFT_ALIGNMENT);
            String pvText = Json.str(c.get("preview"), "");
            if (pvText.length() > 14) pvText = pvText.substring(0, 14) + "…";
            JLabel pv = new JLabel(pvText);
            pv.setFont(FS);
            pv.setForeground(SUB);
            pv.setAlignmentX(Component.LEFT_ALIGNMENT);
            mid.add(n);
            mid.add(Box.createVerticalStrut(4));
            mid.add(pv);
            p.add(mid, BorderLayout.CENTER);

            JPanel right = new JPanel();
            right.setOpaque(false);
            right.setLayout(new BoxLayout(right, BoxLayout.Y_AXIS));
            right.setPreferredSize(new Dimension(50, 46));
            long at = Json.num(c.get("at"), 0);
            JLabel t = new JLabel(at > 0 ? new SimpleDateFormat("HH:mm").format(new Date(at)) : "");
            t.setFont(new Font("SansSerif", Font.PLAIN, 11));
            t.setForeground(SUB);
            t.setAlignmentX(Component.RIGHT_ALIGNMENT);
            right.add(t);
            long unread = Json.num(c.get("unread"), 0);
            if (unread > 0) {
                JLabel badge = new JLabel(String.valueOf(unread), SwingConstants.CENTER) {
                    @Override
                    protected void paintComponent(Graphics g) {
                        Graphics2D g2 = (Graphics2D) g.create();
                        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                        g2.setColor(BRAND);
                        g2.fillOval(0, 0, getWidth(), getHeight());
                        g2.dispose();
                        super.paintComponent(g);
                    }
                };
                badge.setFont(new Font("SansSerif", Font.BOLD, 11));
                badge.setForeground(Color.WHITE);
                badge.setPreferredSize(new Dimension(20, 20));
                badge.setMaximumSize(new Dimension(20, 20));
                badge.setAlignmentX(Component.RIGHT_ALIGNMENT);
                right.add(Box.createVerticalStrut(6));
                right.add(badge);
            }
            p.add(right, BorderLayout.EAST);
            return p;
        }
    }

    /** 圆形首字母头像。 */
    static final class Avatar extends JComponent {
        private final String ch;

        Avatar(String title) {
            ch = title.isEmpty() ? "?" : title.substring(0, 1).toUpperCase();
            setPreferredSize(new Dimension(46, 46));
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(new Color(0xE7F2EC));
            g2.fillOval(0, 0, getWidth(), getHeight());
            g2.setColor(BRAND);
            g2.setFont(new Font("SansSerif", Font.BOLD, 18));
            java.awt.FontMetrics fm = g2.getFontMetrics();
            int w = fm.stringWidth(ch);
            g2.drawString(ch, (getWidth() - w) / 2, getHeight() / 2 + fm.getAscent() / 2 - 2);
            g2.dispose();
        }
    }
}
