package com.xk.remote;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Graphics2D;
import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Iterator;

/** Low-fps JPEG screen capture (data channel friendly). */
public class ScreenCapture {
    private final Robot robot;
    private final Rectangle screen;
    private final int maxWidth;
    private final float quality;

    public ScreenCapture(Robot robot, Rectangle screen) { this(robot, screen, 1280, 0.5f); }

    public ScreenCapture(Robot robot, Rectangle screen, int maxWidth, float quality) {
        this.robot = robot; this.screen = screen; this.maxWidth = maxWidth; this.quality = quality;
    }

    public static Rectangle screenBounds() {
        Rectangle r = new Rectangle();
        try {
            GraphicsEnvironment env = GraphicsEnvironment.getLocalGraphicsEnvironment();
            for (GraphicsDevice gd : env.getScreenDevices()) {
                if (gd.getDefaultConfiguration() != null) r = r.union(gd.getDefaultConfiguration().getBounds());
            }
        } catch (Exception e) { }
        if (r.width <= 0 || r.height <= 0) r = new Rectangle(Toolkit.getDefaultToolkit().getScreenSize());
        return r;
    }

    public byte[] captureJpeg() throws Exception {
        BufferedImage full = robot.createScreenCapture(screen);
        BufferedImage out = full;
        if (full.getWidth() > maxWidth) {
            int w = maxWidth;
            int h = Math.max(1, (int) Math.round(full.getHeight() * (maxWidth / (double) full.getWidth())));
            out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = out.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_SPEED);
            g.drawImage(full, 0, 0, w, h, null);
            g.dispose();
        }
        return encodeJpeg(out, quality);
    }

    private static byte[] encodeJpeg(BufferedImage img, float quality) throws Exception {
        Iterator<ImageWriter> it = ImageIO.getImageWritersByFormatName("jpeg");
        if (!it.hasNext()) return null;
        ImageWriter writer = it.next();
        ImageWriteParam param = writer.getDefaultWriteParam();
        param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
        param.setCompressionQuality(quality);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(64 * 1024);
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(baos)) {
            writer.setOutput(ios);
            writer.write(null, new IIOImage(img, null, null), param);
        } finally {
            writer.dispose();
        }
        return baos.toByteArray();
    }
}