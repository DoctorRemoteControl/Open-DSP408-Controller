package de.drremote.dsp408controller.core.service;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

import de.drremote.dsp408.api.FirBackupDto;
import de.drremote.dsp408controller.core.library.DspLibrary;
import de.drremote.dsp408controller.core.library.DspWriteCapabilities.Operation;
import de.drremote.dsp408controller.core.net.DspClient;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.protocol.DspProtocol;
import de.drremote.dsp408controller.core.protocol.FirFilterType;
import de.drremote.dsp408controller.core.protocol.FirProcessingMode;
import de.drremote.dsp408controller.core.protocol.FirWindowFunction;

/** Owns FIR processing, generator and external coefficient access. */
final class DspFirCommands {
	private static final int FILENAME_BYTES = 8;
	private static final int FILENAME_TABLE_START = 1460;
	private static final int INPUT_TAP_COUNT_START = 142;
	private static final int OUTPUT_FIR_RECORD_START = 596;
	private static final int INPUT_RECORD_STRIDE = 138;
	private static final int OUTPUT_RECORD_STRIDE = 108;
	private static final int VERIFIED_UPLOAD_TAPS = 512;
	private static final int COEFFICIENTS_PER_WINDOW = 13;

	private final Supplier<DspClient> clientSupplier;
	private final Supplier<DspLibrary> librarySupplier;
	private final DspWriteVerifier writeVerifier;
	private final Object firWriteLock;

	DspFirCommands(
			Supplier<DspClient> clientSupplier,
			Supplier<DspLibrary> librarySupplier,
			DspWriteVerifier writeVerifier,
			Object firWriteLock
	) {
		this.clientSupplier = clientSupplier;
		this.librarySupplier = librarySupplier;
		this.writeVerifier = writeVerifier;
		this.firWriteLock = firWriteLock;
	}

	void setProcessingMode(DspChannel output, FirProcessingMode mode) throws IOException {
		requireFirLibrary();
		requireOutput(output);
		verify(Operation.FIR_PROCESSING_MODE, output, "FIR processing mode");
		DspClient target = client();
		synchronized (firWriteLock) {
			target.setFirProcessingMode(output, mode);
		}
	}

	void setGenerator(
			DspChannel output,
			FirFilterType type,
			FirWindowFunction window,
			double highPassFrequencyHz,
			double lowPassFrequencyHz,
			int taps
	) throws IOException {
		requireFirLibrary();
		requireOutput(output);
		verify(Operation.FIR_GENERATOR, output, "FIR generator");

		int normalizedTaps = DspProtocol.firTapRawToCount(DspProtocol.firTapCountToRaw(taps));
		DspClient target = client();
		synchronized (firWriteLock) {
			target.setFirGenerator(output, type, window, highPassFrequencyHz, lowPassFrequencyHz, normalizedTaps);
		}
	}

	List<byte[]> uploadExternalFir(DspParameterSession session, DspChannel channel,
			String name, double[] coefficients, Runnable admitVerified) throws IOException {
		var catalog = session.catalog();
		requireFirLibrary(catalog.library());
		requireAnyChannel(channel);
		if (!catalog.library().writeCapabilities().supports(Operation.EXTERNAL_FIR_UPLOAD, channel)) {
			throw new UnsupportedDspOperationException("External FIR upload is not verified for " + channel.displayName());
		}
		if (!catalog.connected()) {
			throw new DspNotConnectedException("Not connected. Run 'connect' first.");
		}
		if (!catalog.firmwareRecognized()) {
			throw new UnsupportedDspOperationException("External FIR upload requires the verified FIR408 firmware and library");
		}

		boolean input = channel.index() < 4;
		int firstCoefficient = verifiedCoefficientStart(channel);
		boolean verifyCoefficients = firstCoefficient >= 0 && coefficients != null
				&& coefficients.length == VERIFIED_UPLOAD_TAPS;
		double[] upload = verifyCoefficients ? coefficients.clone() : coefficients;
		List<byte[]> payloads;
		if (admitVerified == null) {
			payloads = DspProtocol.buildExternalFirUpload(channel, name, upload, input);
		} else {
			if (!verifyCoefficients || catalog.requiresWriteVerification() || !"FIR408 V0113P".equals(catalog.deviceVersion())) {
				throw new UnsupportedDspOperationException("Verified upload requires 512 taps on FIR408 V0113P LAN InA, InB or Out8");
			}
			payloads = DspProtocol.buildNamedFirUpload(channel, name, upload, input);
			admitVerified.run();
		}
		for (byte[] payload : payloads) {
			session.sendAcknowledged(payload);
		}
		verifyExternalFirMetadata(session, channel, upload.length, payloads.getFirst());
		if (verifyCoefficients) {
			verifyExternalFirCoefficients(session, channel, firstCoefficient, upload);
		}
		return payloads;
	}

	private static void verifyExternalFirMetadata(DspParameterSession session, DspChannel channel,
			int expectedTaps, byte[] nameWrite) throws IOException {
		int index = channel.index();
		boolean input = index < 4;
		int address = input ? INPUT_TAP_COUNT_START + INPUT_RECORD_STRIDE * index
				: OUTPUT_FIR_RECORD_START + OUTPUT_RECORD_STRIDE * (index - 4);
		var record = ByteBuffer.wrap(session.readFreshRecord(address, input ? 4 : 8)).order(ByteOrder.LITTLE_ENDIAN);
		int tapCount = Short.toUnsignedInt(record.getShort(input ? 0 : 6));
		boolean expectedMode = input ? record.getShort(2) == 0 : record.get(0) == FirFilterType.EXTERNAL_FIR.rawValue();
		if (tapCount != expectedTaps || !expectedMode) {
			throw new IOException("DSP acknowledged the FIR upload but tap count or mode differs for " + channel.displayName());
		}

		byte[] actual = storedName(session, channel);
		byte[] expected = Arrays.copyOfRange(nameWrite, 5, 5 + FILENAME_BYTES);
		if (!Arrays.equals(actual, 0, filenameLength(actual), expected, 0, filenameLength(expected))) {
			throw new IOException("DSP acknowledged the FIR upload but its filename differs for " + channel.displayName());
		}
	}

	private static void verifyExternalFirCoefficients(DspParameterSession session, DspChannel channel,
			int firstCoefficient, double[] coefficients) throws IOException {
		try {
			readCoefficients(session, channel, firstCoefficient, coefficients);
		} catch (UnsupportedDspOperationException error) {
			throw new IOException("DSP acknowledged the FIR upload but its coefficients are unavailable for "
					+ channel.displayName(), error);
		}
	}

	static FirBackupDto readExternalFir(DspParameterSession session, DspChannel channel) throws IOException {
		requireAnyChannel(channel);
		int firstCoefficient = verifiedCoefficientStart(channel);
		if (firstCoefficient < 0) {
			throw new UnsupportedDspOperationException("FIR coefficient readback is verified for InA, InB and Out8");
		}
		String name = readExternalFirName(session, channel);
		return new FirBackupDto(channel.displayName().toLowerCase(Locale.ROOT), session.catalog().deviceVersion(),
				name, readCoefficients(session, channel, firstCoefficient, null));
	}

	private static int verifiedCoefficientStart(DspChannel channel) {
		// Only these selector-0 ranges have a complete 512-tap match in the device evidence.
		return switch (channel) {
			case IN_A -> 0;
			case IN_B -> 2048;
			case OUT_8 -> 15360;
			default -> -1;
		};
	}

	private static float[] readCoefficients(DspParameterSession session, DspChannel channel,
			int firstCoefficient, double[] expected) throws IOException {
		float[] coefficients = new float[VERIFIED_UPLOAD_TAPS];
		int tap = 0;
		while (tap < coefficients.length) {
			int position = firstCoefficient + tap;
			int window = position / COEFFICIENTS_PER_WINDOW;
			int slot = position % COEFFICIENTS_PER_WINDOW;
			byte[] bytes;
			try {
				bytes = session.readFirWindow(window);
			} catch (IOException error) {
				throw new IOException("Could not read the DSP FIR window "
						+ window + " for " + channel.displayName(), error);
			}

			ByteBuffer data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
			data.position(slot * Float.BYTES);
			while (data.hasRemaining() && tap < coefficients.length) {
				int bits = data.getInt();
				if (bits == 0xFFFFFFFF && tap == 0) {
					throw new UnsupportedDspOperationException("The DSP has no readable FIR coefficients for this channel.");
				}
				float coefficient = Float.intBitsToFloat(bits);
				if (!Float.isFinite(coefficient)) {
					throw new IOException("DSP FIR coefficient " + tap
							+ " is unavailable for " + channel.displayName());
				}
				if (expected != null && bits != Float.floatToRawIntBits((float) expected[tap])) {
					throw new IOException("DSP acknowledged the FIR upload but coefficient " + tap
							+ " differs for " + channel.displayName());
				}
				coefficients[tap++] = coefficient;
			}
		}
		return coefficients;
	}

	private static byte[] storedName(DspParameterSession session, DspChannel channel) throws IOException {
		return session.readFreshRecord(FILENAME_TABLE_START + FILENAME_BYTES * channel.index(), FILENAME_BYTES);
	}

	static String readExternalFirName(DspParameterSession session, DspChannel channel) throws IOException {
		var catalog = session.catalog();
		if (!catalog.connected() || !catalog.firmwareRecognized() || catalog.requiresWriteVerification()
				|| !"FIR408 V0113P".equals(catalog.deviceVersion())) {
			throw new UnsupportedDspOperationException("FIR filename readback requires FIR408 V0113P LAN");
		}
		byte[] name = storedName(session, channel);
		int length = filenameLength(name);
		for (int i = 0; i < length; i++) {
			if (name[i] < 0x20 || name[i] > 0x7e) throw new IOException("Invalid stored FIR filename");
		}
		return new String(name, 0, length, StandardCharsets.US_ASCII);
	}

	private static int filenameLength(byte[] name) {
		int length = name.length;
		while (length > 0 && (name[length - 1] == 0 || name[length - 1] == 0x20)) length--;
		return length;
	}

	private DspClient client() {
		return clientSupplier.get();
	}

	private void requireFirLibrary() {
		requireFirLibrary(librarySupplier.get());
	}

	private static void requireFirLibrary(DspLibrary library) {
		if (!library.hasFirFeatures()) {
			throw new UnsupportedDspOperationException(
					"FIR features are not available in " + library.libraryType()
			);
		}
	}

	private void verify(Operation operation, DspChannel channel, String label) {
		writeVerifier.require(operation, channel, label);
	}

	private static void requireOutput(DspChannel channel) {
		if (channel == null || channel.index() < 4 || channel.index() > 11) {
			throw new IllegalArgumentException("Output channel required: Out1..Out8");
		}
	}

	private static void requireAnyChannel(DspChannel channel) {
		if (channel == null || channel.index() < 0 || channel.index() > 11) {
			throw new IllegalArgumentException("Channel required: InA..InD or Out1..Out8");
		}
	}
}
