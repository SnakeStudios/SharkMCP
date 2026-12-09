package net.snakestudios.sharkmcp;

import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FramesTest {
	@Test
	void smallFrameIsNotUpscaled() throws Exception {
		byte[] jpeg = Frames.toJpeg(640, 360, (x, y) -> 0xFF112233);
		BufferedImage image = Frames.read(jpeg);
		assertEquals(640, image.getWidth());
		assertEquals(360, image.getHeight());
		assertTrue(jpeg[0] == (byte) 0xFF && jpeg[1] == (byte) 0xD8);
	}

	@Test
	void exact720pStays720p() throws Exception {
		BufferedImage image = Frames.read(Frames.toJpeg(1280, 720, (x, y) -> x == 0 && y == 0 ? 0xFFFF0000 : 0xFF000000));
		assertEquals(1280, image.getWidth());
		assertEquals(720, image.getHeight());
	}

	@Test
	void fourKIsQuarteredNotCropped() throws Exception {
		BufferedImage image = Frames.read(Frames.toJpeg(3840, 2160, (x, y) -> color(x, y)));
		assertEquals(1280, image.getWidth());
		assertEquals(720, image.getHeight());
		assertClose(0xFFFF0000, image.getRGB(20, 20));
		assertClose(0xFF00FF00, image.getRGB(1259, 699));
	}

	@Test
	void tenEightyPIsScaledWithoutCropping() throws Exception {
		BufferedImage image = Frames.read(Frames.toJpeg(1920, 1080, (x, y) -> {
			if (x < 320 || x >= 1600) return 0xFFFF00FF;
			return 0xFF00FFFF;
		}));
		assertEquals(1280, image.getWidth());
		assertEquals(720, image.getHeight());
		assertClose(0xFFFF00FF, image.getRGB(0, 360));
		assertClose(0xFF00FFFF, image.getRGB(640, 360));
		assertClose(0xFFFF00FF, image.getRGB(1279, 360));
	}

	@Test
	void portraitIsScaledTo720Tall() throws Exception {
		BufferedImage image = Frames.read(Frames.toJpeg(1000, 2000, (x, y) -> y < 640 ? 0xFFFF0000 : 0xFF0000FF));
		assertEquals(360, image.getWidth());
		assertEquals(720, image.getHeight());
		assertClose(0xFFFF0000, image.getRGB(180, 10));
		assertClose(0xFF0000FF, image.getRGB(180, 710));
	}

	@Test
	void ultrawideFitsWidthWithoutCropping() throws Exception {
		BufferedImage image = Frames.read(Frames.toJpeg(2560, 1080,
				(x, y) -> x < 1280 ? 0xFFFF0000 : 0xFF00FF00));
		assertEquals(1280, image.getWidth());
		assertEquals(540, image.getHeight());
		assertClose(0xFFFF0000, image.getRGB(10, 270));
		assertClose(0xFF00FF00, image.getRGB(1270, 270));
	}

	@Test
	void emptyFrameIsRejected() {
		assertThrows(IllegalArgumentException.class, () -> Frames.toJpeg(0, 10, (x, y) -> 0));
		assertThrows(IllegalArgumentException.class, () -> Frames.toJpeg(10, 0, (x, y) -> 0));
	}

	@Test
	void intArrayOverloadMatchesThePixelSource() throws Exception {
		int[] pixels = new int[4 * 4];
		for (int y = 0; y < 4; y++) {
			for (int x = 0; x < 4; x++) {
				int value = (y * 4 + x) * 17;
				pixels[y * 4 + x] = 0xFF000000 | value << 16 | value << 8 | value;
			}
		}
		BufferedImage image = Frames.read(Frames.toJpeg(4, 4, pixels));
		assertEquals(4, image.getWidth());
		assertEquals(4, image.getHeight());
		assertClose(0xFF000000, image.getRGB(0, 0));
		assertClose(0xFFFFFFFF, image.getRGB(3, 3));
		BufferedImage viaLambda = Frames.read(Frames.toJpeg(4, 4, (x, y) -> pixels[y * 4 + x]));
		for (int y = 0; y < 4; y++) {
			for (int x = 0; x < 4; x++) {
				assertEquals(viaLambda.getRGB(x, y), image.getRGB(x, y));
			}
		}
		assertThrows(IllegalArgumentException.class, () -> Frames.toJpeg(4, 4, new int[3]));
	}

	private static int color(int x, int y) {
		if (x < 120 && y < 120) return 0xFFFF0000;
		if (x >= 3720 && y >= 2040) return 0xFF00FF00;
		return 0xFF000000;
	}

	private static void assertClose(int expected, int actual) {
		for (int shift = 16; shift >= 0; shift -= 8) {
			int delta = Math.abs(((expected >> shift) & 0xFF) - ((actual >> shift) & 0xFF));
			assertTrue(delta < 30, Integer.toHexString(expected) + " vs " + Integer.toHexString(actual));
		}
	}
}
