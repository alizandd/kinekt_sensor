package dev.ps1stream.tv;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Sega Genesis / Mega Drive cartridges: free homebrew games whose authors give them away on
 * itch.io. A cartridge ID starts with "md-". The ROM is read from files/roms/<id>.bin on the TV
 * (pushed with adb), or downloaded once from <server>/md/<id>.bin into the same place.
 */
final class CartGames {
    /** Genesis pad buttons as libretro joypad bits (Genesis Plus GX: Y = A, B = B, A = C). */
    static final int MD_A = 1, MD_B = 0, MD_C = 8;

    static final class Cart {
        final String id, name, credit, title;
        final int gas, brake;    // libretro bits pressed by the Milo wheel (push = gas, pull = brake)
        Cart(String id, String name, String credit, int gas, int brake) {
            this.id = id; this.name = name; this.credit = credit; this.gas = gas; this.brake = brake;
            title = name + " (Sega, " + credit + ")";
        }
    }

    static final Cart[] ALL = {
        new Cart("md-gzero", "G-Zero", "homebrew by gasega68k", MD_B, MD_A),
        new Cart("md-ddr", "Defrag Death Race", "homebrew by Safety Stoat Studios", MD_B, MD_A),
        new Cart("md-gravibots", "Gravibots", "homebrew by RetroSouls", MD_A, MD_B),
        new Cart("md-irena", "Irena: Genesis Metal Fury — demo", "homebrew by White Ninja", MD_A, MD_B),
        new Cart("md-scb", "Space Cavern Blaster", "homebrew by dotmos", MD_A, MD_B),
    };

    private CartGames() {}

    static boolean isCart(String id) { return id != null && id.startsWith("md-"); }

    static Cart find(String id) {
        for (Cart c : ALL) if (c.id.equals(id)) return c;
        return new Cart(id, id.substring(3), "Mega Drive", MD_B, MD_A);   // a ROM dropped into files/roms
    }

    private static final String[] EXTS = {".bin", ".md", ".gen", ".smd"};

    private static String romExt(String name) {
        String n = name.toLowerCase(java.util.Locale.ROOT);
        for (String e : EXTS) if (n.endsWith(e)) return e;
        return null;
    }

    /**
     * Cartridges found in files/roms (pushed there with adb). The file name is the title:
     * "Streets of Rage 2.bin" -> id "md-Streets of Rage 2". Built-in games use "md-<id>.bin".
     */
    static java.util.List<String> scan(File romDir) {
        java.util.List<String> out = new java.util.ArrayList<>();
        File[] files = romDir.listFiles();
        if (files == null) return out;
        java.util.Arrays.sort(files);
        for (File f : files) {
            String e = romExt(f.getName());
            if (e == null || !f.isFile() || f.length() == 0) continue;
            String base = f.getName().substring(0, f.getName().length() - e.length()).replace(",", " ");
            out.add(base.startsWith("md-") ? base : "md-" + base);
        }
        return out;
    }

    /** Local ROM file, downloading it from the server first if needed. */
    static File rom(File romDir, String server, String id) throws IOException {
        for (String e : EXTS) {
            for (String base : new String[]{id, id.substring(3)}) {
                File f = new File(romDir, base + e);
                if (f.isFile() && f.length() > 0) return f;
            }
        }
        File f = new File(romDir, id + ".bin");
        romDir.mkdirs();
        String base = server == null ? "" : server.trim();
        if (!base.endsWith("/")) base += "/";
        HttpURLConnection c = (HttpURLConnection) new URL(base + "md/" + id + ".bin").openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(20000);
        try {
            if (c.getResponseCode() != 200) throw new IOException("ROM not on the TV and HTTP " + c.getResponseCode() + " from the server");
            File tmp = new File(romDir, id + ".part");
            try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            if (!tmp.renameTo(f)) throw new IOException("could not save the ROM");
            return f;
        } finally {
            c.disconnect();
        }
    }
}
