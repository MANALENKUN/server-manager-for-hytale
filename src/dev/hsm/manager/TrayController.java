package dev.hsm.manager;

import java.awt.AWTException;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.RenderingHints;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.image.BufferedImage;

/** System tray icon with the compact / panel / browser / exit menu. */
public final class TrayController {
    /** Callbacks implemented by the main class. */
    public interface Actions {
        void showCompact();

        void showPanel();

        void openInBrowser();

        void quit(boolean stopServers);

        boolean hasManagedRunning();
    }

    private TrayIcon icon;
    private volatile String currentTitle = ManagerConfig.DEFAULT_APP_TITLE;

    public boolean install(Actions a) {
        return install(a, ManagerConfig.DEFAULT_APP_TITLE);
    }

    public boolean install(Actions a, String title) {
        currentTitle = ManagerConfig.normalizeAppTitle(title);
        if (!SystemTray.isSupported()) {
            return false;
        }
        PopupMenu menu = new PopupMenu();
        add(menu, "コンパクト表示", a::showCompact);
        add(menu, "パネル展開", a::showPanel);
        add(menu, "ブラウザで開く", a::openInBrowser);
        menu.addSeparator();
        add(menu, "全停止して終了", () -> a.quit(true));
        add(menu, "終了", () -> {
            if (a.hasManagedRunning()) {
                String[] opts = {"全停止して終了", "サーバーは動かしたまま終了", "キャンセル"};
                int r = javax.swing.JOptionPane.showOptionDialog(null,
                        "管理画面から起動したサーバーが稼働中です。",
                        currentTitle, javax.swing.JOptionPane.DEFAULT_OPTION,
                        javax.swing.JOptionPane.QUESTION_MESSAGE, null, opts, opts[0]);
                if (r == 0) {
                    a.quit(true);
                } else if (r == 1) {
                    a.quit(false);
                }
            } else {
                a.quit(false);
            }
        });
        icon = new TrayIcon(makeImage(), currentTitle, menu);
        icon.setImageAutoSize(true);
        icon.addActionListener(e -> a.showPanel());
        try {
            SystemTray.getSystemTray().add(icon);
            return true;
        } catch (AWTException ex) {
            return false;
        }
    }

    public void updateTitle(String title) {
        currentTitle = ManagerConfig.normalizeAppTitle(title);
        if (icon != null) {
            icon.setToolTip(currentTitle);
        }
    }

    public void remove() {
        if (icon != null && SystemTray.isSupported()) {
            SystemTray.getSystemTray().remove(icon);
        }
    }

    private static void add(PopupMenu m, String label, Runnable r) {
        MenuItem mi = new MenuItem(label);
        mi.addActionListener(e -> new Thread(r, "tray-action").start());
        m.add(mi);
    }

    private static BufferedImage makeImage() {
        int n = 64;
        BufferedImage img = new BufferedImage(n, n, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(new Color(0x0B1220));
        g.fillRoundRect(2, 2, n - 4, n - 4, 18, 18);
        g.setColor(new Color(0x38BDF8));
        g.setStroke(new java.awt.BasicStroke(4f));
        g.drawRoundRect(4, 4, n - 8, n - 8, 16, 16);
        g.setFont(new Font("Segoe UI", Font.BOLD, 40));
        g.drawString("H", 18, 46);
        g.dispose();
        return img;
    }
}
