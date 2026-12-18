package com.modsync;

import javax.swing.BorderFactory;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GraphicsEnvironment;

/**
 * Lightweight Swing splash progress dialog displayed during Fabric PreLaunch.
 */
public final class SyncProgressWindow {
    private JFrame frame;
    private JLabel titleLabel;
    private JLabel statusLabel;
    private JProgressBar progressBar;
    private final boolean headless;

    public SyncProgressWindow() {
        this.headless = GraphicsEnvironment.isHeadless();
        if (headless) return;
        try {
            SwingUtilities.invokeAndWait(() -> {
                frame = new JFrame("FriendModSync - 正在同步模组");
                frame.setUndecorated(true);
                frame.setAlwaysOnTop(true);
                frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);

                JPanel panel = new JPanel(new BorderLayout(8, 10));
                panel.setBackground(new Color(20, 24, 34));
                panel.setBorder(BorderFactory.createCompoundBorder(
                        BorderFactory.createLineBorder(new Color(68, 138, 255), 2),
                        BorderFactory.createEmptyBorder(14, 18, 14, 18)
                ));
                panel.setPreferredSize(new Dimension(430, 118));

                titleLabel = new JLabel("正在连接房主检查模组更新...");
                titleLabel.setForeground(Color.WHITE);
                titleLabel.setFont(new Font("Microsoft YaHei UI", Font.BOLD, 14));

                progressBar = new JProgressBar(0, 100);
                progressBar.setIndeterminate(true);
                progressBar.setStringPainted(true);
                progressBar.setForeground(new Color(68, 138, 255));
                progressBar.setBackground(new Color(38, 43, 58));

                statusLabel = new JLabel("准备中...");
                statusLabel.setForeground(new Color(185, 198, 224));
                statusLabel.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 12));

                panel.add(titleLabel, BorderLayout.NORTH);
                panel.add(progressBar, BorderLayout.CENTER);
                panel.add(statusLabel, BorderLayout.SOUTH);

                frame.setContentPane(panel);
                frame.pack();
                frame.setLocationRelativeTo(null);
                frame.setVisible(true);
            });
        } catch (Throwable ignored) {
        }
    }

    public void update(String title, String status, int percent) {
        System.out.println("[ModSync-PreLaunch] " + title + " | " + status);
        if (headless || frame == null) return;
        SwingUtilities.invokeLater(() -> {
            if (title != null) titleLabel.setText(title);
            if (status != null) statusLabel.setText(status);
            if (percent < 0) {
                progressBar.setIndeterminate(true);
                progressBar.setString("连接中...");
            } else {
                progressBar.setIndeterminate(false);
                progressBar.setValue(Math.max(0, Math.min(100, percent)));
                progressBar.setString(percent + "%");
            }
        });
    }

    public void close() {
        if (headless || frame == null) return;
        try {
            SwingUtilities.invokeLater(() -> {
                if (frame != null) {
                    frame.dispose();
                    frame = null;
                }
            });
        } catch (Throwable ignored) {
        }
    }
}
