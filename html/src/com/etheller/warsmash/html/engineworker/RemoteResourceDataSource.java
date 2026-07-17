package com.etheller.warsmash.html.engineworker;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

import org.teavm.jso.JSBody;
import org.teavm.jso.typedarrays.Int8Array;

import com.etheller.warsmash.datasources.DataSource;

/**
 * Read-only browser data source backed by the platform's extracted-resource
 * endpoint. The worker downloads a compact path manifest at boot; individual
 * model, texture, sound and data files are fetched synchronously on first use
 * and then cached in worker memory. Dedicated workers permit synchronous XHR,
 * which preserves Warsmash's synchronous {@link DataSource} contract without
 * copying the complete Warcraft resource set into the web build or Git.
 */
public final class RemoteResourceDataSource implements DataSource {
	private final Set<String> listfile;

	public RemoteResourceDataSource() {
		final String joined = joinedPaths();
		if ((joined == null) || joined.isEmpty()) {
			this.listfile = Collections.emptySet();
		}
		else {
			this.listfile = Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(joined.split("\n"))));
		}
	}

	public boolean isAvailable() {
		return !this.listfile.isEmpty();
	}

	@Override
	public InputStream getResourceAsStream(final String filepath) {
		final byte[] bytes = readBytes(filepath);
		return bytes == null ? null : new ByteArrayInputStream(bytes);
	}

	@Override
	public File getFile(final String filepath) {
		return null;
	}

	@Override
	public File getDirectory(final String filepath) {
		return null;
	}

	@Override
	public ByteBuffer read(final String path) {
		final byte[] bytes = readBytes(path);
		return bytes == null ? null : ByteBuffer.wrap(bytes);
	}

	@Override
	public boolean has(final String filepath) {
		return filepath != null && hasImpl(filepath);
	}

	@Override
	public Collection<String> getListfile() {
		return this.listfile;
	}

	@Override
	public void close() {
	}

	private static byte[] readBytes(final String path) {
		if (path == null) {
			return null;
		}
		final Int8Array array = readImpl(path);
		if (array == null) {
			return null;
		}
		final byte[] bytes = new byte[array.getLength()];
		for (int index = 0; index < bytes.length; index++) {
			bytes[index] = array.get(index);
		}
		return bytes;
	}

	@JSBody(script = "return self.__wewarResourcePaths ? self.__wewarResourcePaths.join('\\n') : '';")
	private static native String joinedPaths();

	@JSBody(params = { "path" }, script = "return self.__wewarHasResource ? self.__wewarHasResource(path) : false;")
	private static native boolean hasImpl(String path);

	@JSBody(params = { "path" }, script = "return self.__wewarReadResource ? self.__wewarReadResource(path) : null;")
	private static native Int8Array readImpl(String path);
}
