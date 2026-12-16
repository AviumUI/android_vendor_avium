/*
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.imageio.ImageIO;

/**
 * Self-contained host tool to resize PNG frames in a bootanimation directory tree without
 * depending on external ImageMagick/mogrify binaries.
 */
public final class BootAnimResizer {
    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        if (args.length != 3) {
            System.err.println("Usage: BootAnimResizer <rootDir> <targetWidth> <targetHeight>");
            System.exit(1);
        }
        final Path root = Paths.get(args[0]);
        final int targetW = Integer.parseInt(args[1]);
        final int targetH = Integer.parseInt(args[2]);
        if (targetW <= 0 || targetH <= 0) {
            throw new IllegalArgumentException("Invalid target size: " + targetW + "x" + targetH);
        }

        final List<Path> pngs;
        try (Stream<Path> walk = Files.walk(root)) {
            pngs = walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".png"))
                    .collect(Collectors.toList());
        }

        pngs.parallelStream().forEach(path -> {
            try {
                resizePng(path.toFile(), targetW, targetH);
            } catch (IOException e) {
                throw new RuntimeException("Failed resizing " + path, e);
            }
        });
    }

    private static void resizePng(File file, int targetW, int targetH) throws IOException {
        final BufferedImage src = ImageIO.read(file);
        if (src == null) {
            throw new IOException("Unreadable PNG: " + file);
        }
        if (src.getWidth() == targetW && src.getHeight() == targetH) {
            return;
        }
        final int type = src.getColorModel().hasAlpha()
                ? BufferedImage.TYPE_INT_ARGB
                : BufferedImage.TYPE_INT_RGB;
        final BufferedImage dst = new BufferedImage(targetW, targetH, type);
        final Graphics2D g = dst.createGraphics();
        try {
            g.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(
                    RenderingHints.KEY_RENDERING,
                    RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(
                    RenderingHints.KEY_ANTIALIASING,
                    RenderingHints.VALUE_ANTIALIAS_ON);
            g.drawImage(src, 0, 0, targetW, targetH, null);
        } finally {
            g.dispose();
        }
        if (!ImageIO.write(dst, "png", file)) {
            throw new IOException("No PNG writer available for " + file);
        }
    }
}
