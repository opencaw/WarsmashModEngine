package com.etheller.warsmash.html;

import java.util.HashMap;
import java.util.Map;

import com.badlogic.gdx.graphics.g2d.BitmapFont;
import com.etheller.warsmash.datasources.DataSource;
import com.etheller.warsmash.parsers.fdf.DynamicFontGeneratorHolder;
import com.etheller.warsmash.parsers.fdf.FontGeneratorHolder;
import com.etheller.warsmash.parsers.fdf.FontParameter;
import com.etheller.warsmash.units.Element;
import com.etheller.warsmash.util.DataSourceFileHandle;

/**
 * Web backing for {@link DynamicFontGeneratorHolder}. TeaVM cannot use the
 * native FreeType path, so the web build loads a pre-baked BitmapFont from the
 * mounted resource directory when available and falls back to libGDX's built-in
 * default BitmapFont otherwise.
 *
 * <p>Crucially, this file contains zero {@code gdx.graphics.g2d.freetype.*}
 * references, so installing it on web keeps FreeType entirely off the
 * reachability graph.
 */
final class WebDynamicFontGeneratorHolder implements DynamicFontGeneratorHolder {
	private static final String WEB_UI_FONT = "Fonts/wewar-ui.fnt";
	private static final String WEB_UI_FONT_IMAGE = "Fonts/wewar-ui.png";

	private final DataSource dataSource;
	private final Element skin;
	private final Map<String, FontGeneratorHolder> fontNameToGenerator = new HashMap<>();

	WebDynamicFontGeneratorHolder(final DataSource dataSource, final Element skin) {
		this.dataSource = dataSource;
		this.skin = skin;
	}

	@Override
	public FontGeneratorHolder getFontGenerator(final String font) {
		FontGeneratorHolder holder = this.fontNameToGenerator.get(font);
		if (holder == null) {
			holder = new WebBitmapFontHolder(this.dataSource);
			this.fontNameToGenerator.put(font, holder);
		}
		return holder;
	}

	@Override
	public void dispose() {
		for (final FontGeneratorHolder holder : this.fontNameToGenerator.values()) {
			holder.dispose();
		}
		this.fontNameToGenerator.clear();
	}

	private static final class WebBitmapFontHolder implements FontGeneratorHolder {
		private final DataSource dataSource;
		private BitmapFont defaultFont;

		private WebBitmapFontHolder(final DataSource dataSource) {
			this.dataSource = dataSource;
		}

		@Override
		public BitmapFont generateFont(final FontParameter parameter) {
			if (this.defaultFont == null) {
				this.defaultFont = createFont();
			}
			return this.defaultFont;
		}

		private BitmapFont createFont() {
			if (this.dataSource.has(WEB_UI_FONT) && this.dataSource.has(WEB_UI_FONT_IMAGE)) {
				try {
					return new BitmapFont(new DataSourceFileHandle(this.dataSource, WEB_UI_FONT),
							new DataSourceFileHandle(this.dataSource, WEB_UI_FONT_IMAGE), false);
				}
				catch (final Throwable t) {
					System.err.println("Failed to load web UI bitmap font " + WEB_UI_FONT + ": " + t);
					t.printStackTrace();
				}
			}
			else {
				System.err.println("Web UI bitmap font missing: " + WEB_UI_FONT + "=" + this.dataSource.has(WEB_UI_FONT)
						+ ", " + WEB_UI_FONT_IMAGE + "=" + this.dataSource.has(WEB_UI_FONT_IMAGE));
			}
			return new BitmapFont();
		}

		@Override
		public void dispose() {
			if (this.defaultFont != null) {
				this.defaultFont.dispose();
				this.defaultFont = null;
			}
		}
	}
}
