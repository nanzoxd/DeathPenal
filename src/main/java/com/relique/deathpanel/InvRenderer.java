package com.relique.deathpanel;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Draws a Minecraft-style inventory picture. Uses no fonts, so it works on headless servers. */
final class InvRenderer {
    record Slot(String material, int amount, double durabilityLeft, boolean enchanted) {}

    private static final int CELL = 36, PAD = 14, GAP = 10;
    private static final String[] DIGITS = {
            "111101101101111", "010110010010111", "111001111100111", "111001111001111", "101101111001001",
            "111100111001111", "111100111101111", "111001001001001", "111101111101111", "111101111001111"};
    private final Map<String, BufferedImage> icons = new ConcurrentHashMap<>();

    /** slots: 41 player slots. Armour + off hand on top, then storage, then hot bar. */
    byte[] inventory(Slot[] s) throws IOException {
        int w = PAD * 2 + CELL * 9, h = PAD * 2 + CELL * 5 + GAP * 2;
        BufferedImage img = canvas(w, h);
        Graphics2D g = img.createGraphics();
        int[] armour = {39, 38, 37, 36};
        for (int i = 0; i < 4; i++) slot(g, PAD + i * CELL, PAD, s[armour[i]]);
        slot(g, PAD + 5 * CELL, PAD, s[40]);
        for (int i = 9; i < 36; i++) slot(g, PAD + (i % 9) * CELL, PAD + CELL + GAP + (i / 9 - 1) * CELL, s[i]);
        for (int i = 0; i < 9; i++) slot(g, PAD + i * CELL, PAD + CELL * 4 + GAP * 2, s[i]);
        g.dispose();
        return png(img);
    }

    private BufferedImage canvas(int w, int h) {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(198, 198, 198));
        g.fillRect(0, 0, w, h);
        g.dispose();
        return img;
    }

    private void slot(Graphics2D g, int x, int y, Slot s) {
        g.setColor(new Color(55, 55, 55));
        g.fillRect(x, y, CELL, CELL);
        g.setColor(Color.WHITE);
        g.fillRect(x + 2, y + 2, CELL - 2, CELL - 2);
        g.setColor(new Color(139, 139, 139));
        g.fillRect(x + 2, y + 2, CELL - 4, CELL - 4);
        if (s == null) return;
        if (s.enchanted()) {
            g.setColor(new Color(150, 70, 220, 90));
            g.fillRect(x + 2, y + 2, CELL - 4, CELL - 4);
        }
        BufferedImage icon = icon(s.material());
        if (icon != null) g.drawImage(icon, x + 2, y + 2, 32, 32, null);
        else { // newer item with no icon: show something instead of an empty slot
            g.setColor(new Color(248, 0, 248));
            g.fillRect(x + 10, y + 10, 16, 16);
        }
        if (s.durabilityLeft() < 1) {
            double d = Math.max(0, s.durabilityLeft());
            g.setColor(Color.BLACK);
            g.fillRect(x + 4, y + 30, 28, 4);
            g.setColor(Color.getHSBColor((float) (d / 3), 1f, 1f));
            g.fillRect(x + 4, y + 30, (int) Math.round(28 * d), 2);
        }
        if (s.amount() > 1) number(g, x + CELL - 2, y + CELL - 13, s.amount());
    }

    private void number(Graphics2D g, int right, int top, int value) {
        String t = Integer.toString(value);
        int x = right - t.length() * 8;
        for (char ch : t.toCharArray()) {
            String bits = DIGITS[ch - '0'];
            for (int pass = 0; pass < 2; pass++) {
                g.setColor(pass == 0 ? Color.BLACK : Color.WHITE);
                int off = pass == 0 ? 2 : 0;
                for (int i = 0; i < 15; i++) {
                    if (bits.charAt(i) == '1') g.fillRect(x + (i % 3) * 2 + off, top + (i / 3) * 2 + off, 2, 2);
                }
            }
            x += 8;
        }
    }

    private BufferedImage icon(String material) {
        return load().get(material);
    }

    /** All icons live in one sheet (icons.png); icons.txt names them in order, 40 per row. */
    private synchronized Map<String, BufferedImage> load() {
        if (!icons.isEmpty()) return icons;
        try (InputStream sheet = InvRenderer.class.getResourceAsStream("/icons.png");
             InputStream names = InvRenderer.class.getResourceAsStream("/icons.txt")) {
            if (sheet == null || names == null) return icons;
            BufferedImage all = ImageIO.read(sheet);
            String[] list = new String(names.readAllBytes(), StandardCharsets.UTF_8).split("\\R");
            for (int i = 0; i < list.length; i++) {
                icons.put(list[i], all.getSubimage(i % 40 * 32, i / 40 * 32, 32, 32));
            }
        } catch (IOException ignored) {
            // slots then show the "no icon" square
        }
        return icons;
    }

    private static byte[] png(BufferedImage img) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }
}
