package net.snakestudios.sharkmcp;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

/** Downscale a framebuffer to fit within 1280x720 and encode it as JPEG. */
public final class Frames {
	public static final int MAX_WIDTH = 1280;
	public static final int MAX_HEIGHT = 720;

	private Frames() {}

	/** Scale down to fit the limits, preserving the whole frame. */
	public static byte[] toJpeg(int width, int height, Argb pixel) throws Exception {
		if (width < 1 || height < 1) throw new IllegalArgumentException("empty image");
		int[] pixels = new int[width * height];
		for (int y = 0; y < height; y++) {
			for (int x = 0; x < width; x++) {
				pixels[y * width + x] = pixel.at(x, y);
			}
		}
		return toJpeg(width, height, pixels);
	}

	/** Same downscale, taking the ARGB pixels row by row. */
	public static byte[] toJpeg(int width, int height, int[] argb) throws Exception {
		if (width < 1 || height < 1) throw new IllegalArgumentException("empty image");
		if (argb == null || argb.length < width * height) throw new IllegalArgumentException("not enough pixels");

		int tw = width;
		int th = height;
		if (width > MAX_WIDTH || height > MAX_HEIGHT) {
			// Fit inside the limits without cropping. Compare aspect ratios with integer math.
			if ((long) width * MAX_HEIGHT > (long) height * MAX_WIDTH) {
				tw = MAX_WIDTH;
				th = (int) Math.max(1, Math.round((double) height * MAX_WIDTH / width));
				if (th > MAX_HEIGHT) th = MAX_HEIGHT;
			} else {
				th = MAX_HEIGHT;
				tw = (int) Math.max(1, Math.round((double) width * MAX_HEIGHT / height));
				if (tw > MAX_WIDTH) tw = MAX_WIDTH;
			}
		}

		BufferedImage image;
		if (tw == width && th == height) {
			image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
			image.setRGB(0, 0, width, height, argb, 0, width);
		} else {
			BufferedImage source = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
			source.setRGB(0, 0, width, height, argb, 0, width);
			image = new BufferedImage(tw, th, BufferedImage.TYPE_INT_RGB);
			Graphics2D graphics = image.createGraphics();
			try {
				graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
				graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
				graphics.drawImage(source, 0, 0, tw, th, null);
			} finally {
				graphics.dispose();
			}
		}
		return jpeg(image);
	}

	public static byte[] jpeg(BufferedImage image) throws Exception {
		int capacity = Math.max(16384, image.getWidth() * image.getHeight() / 4);
		ByteArrayOutputStream bytes = new ByteArrayOutputStream(capacity);
		ImageWriter writer = ImageIO.getImageWritersByFormatName("jpg").next();
		ImageWriteParam param = writer.getDefaultWriteParam();
		param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
		param.setCompressionQuality(0.6f);
		writer.setOutput(new MemoryCacheImageOutputStream(bytes));
		writer.write(null, new IIOImage(image, null, null), param);
		writer.dispose();
		return bytes.toByteArray();
	}

	public static BufferedImage read(byte[] jpeg) throws Exception {
		return ImageIO.read(new ByteArrayInputStream(jpeg));
	}

	@FunctionalInterface
	public interface Argb {
		int at(int x, int y);
	}
}
