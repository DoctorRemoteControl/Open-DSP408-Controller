package de.drremote.dsp408controller.core.service;

import java.io.IOException;
import java.util.List;
import java.util.function.Supplier;

import de.drremote.dsp408controller.core.codec.DspCodecRegistry;
import de.drremote.dsp408controller.core.codec.DspCodecRegistry.FilterCodecs;
import de.drremote.dsp408controller.core.codec.ValueCodec;
import de.drremote.dsp408controller.core.library.ClassicMeterOnlyProfile;
import de.drremote.dsp408controller.core.library.CompactPeq;
import de.drremote.dsp408controller.core.library.DspLibrary;
import de.drremote.dsp408controller.core.library.DspWriteCapabilities.Operation;
import de.drremote.dsp408controller.core.library.OutputPeqBandDefaults;
import de.drremote.dsp408controller.core.net.DspClient;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.protocol.DspProtocol;
import de.drremote.dsp408controller.core.protocol.PeqFilterType;
import de.drremote.dsp408controller.core.state.DspState;
import de.drremote.dsp408controller.core.state.PeqBandState;

/** Owns state-preserving PEQ and GEQ writes. */
final class DspPeqCommands {
	private static final String OUTPUT_PEQ_INCOMPLETE_MESSAGE =
			"Band state incomplete. Run scanblocks first so output gain/frequency/Q/type/bypass are known. "
					+ "The filter type may use an explicit library default; bypass never falls back.";
	private static final String INPUT_PEQ_INCOMPLETE_MESSAGE =
			"Band state incomplete. Run scanblocks first so input gain/frequency/Q/type/bypass are known.";
	private static final String INPUT_GEQ_RANGE_MESSAGE = "Input GEQ band index must be in range 1..31";

	private final DspController controller;
	private final DspState state;
	private final Supplier<DspClient> clientSupplier;
	private final Supplier<DspLibrary> librarySupplier;
	private final Supplier<FilterCodecs> filterCodecs;
	private final DspWriteVerifier writeVerifier;

	DspPeqCommands(
			DspController controller,
			DspState state,
			Supplier<DspClient> clientSupplier,
			Supplier<DspLibrary> librarySupplier,
			Supplier<FilterCodecs> filterCodecs,
			DspWriteVerifier writeVerifier
	) {
		this.controller = controller;
		this.state = state;
		this.clientSupplier = clientSupplier;
		this.librarySupplier = librarySupplier;
		this.filterCodecs = filterCodecs;
		this.writeVerifier = writeVerifier;
	}

	void setOutputPeqFrequency(DspChannel channel, int peqIndex, double hz) throws IOException {
		requireOutput(channel);
		if (writeCompactBand(channel, peqIndex, null, hz, null, null, null)) return;
		verify(Operation.OUTPUT_PEQ, channel, "Output PEQ");
		PeqBandState resolved = requireKnownOutputPeqBand(channel, peqIndex);
		FilterCodecs codecs = filterCodecs.get();
		double normalizedFrequencyHz = normalize(codecs.frequency(), hz);

		writeBand(channel, peqIndex, resolved.gainDb(), normalizedFrequencyHz,
				resolved.qSelector(codecs.q()), resolved.filterType(), resolved.bypass(), codecs);
	}

	void setOutputPeqQRaw(DspChannel channel, int peqIndex, int qRaw) throws IOException {
		requireOutput(channel);
        if (compactProfile() != null) {
            if (qRaw < 0 || qRaw > CompactPeq.MAX_Q) throw new IllegalArgumentException("PEQ Q code outside range 0..100");
            controller.writeCompactPeq(channel, peqIndex, old ->
                    new CompactPeq.Band(old.gain(), old.frequency(), qRaw, old.type(), old.bypass()));
            return;
        }
		verify(Operation.OUTPUT_PEQ, channel, "Output PEQ");
		PeqBandState resolved = requireKnownOutputPeqBand(channel, peqIndex);
		FilterCodecs codecs = filterCodecs.get();

		writeBand(channel, peqIndex, resolved.gainDb(), resolved.frequencyHz(), Math.clamp(qRaw, 0, 100),
				resolved.filterType(), resolved.bypass(), codecs);
	}

	void setOutputPeqGainCode(DspChannel channel, int peqIndex, int gainCode) throws IOException {
		requireOutput(channel);
        if (compactProfile() != null) {
            if (gainCode < 0 || gainCode > CompactPeq.MAX_GAIN) {
                throw new IllegalArgumentException("PEQ gain code outside range 0..240");
            }
            controller.writeCompactPeq(channel, peqIndex, old ->
                    new CompactPeq.Band(gainCode, old.frequency(), old.q(), old.type(), old.bypass()));
            return;
        }
		setOutputPeqGain(channel, peqIndex, DspCodecRegistry.peqGain().rawToDouble(gainCode));
	}

	void setOutputPeqQ(DspChannel channel, int peqIndex, double q) throws IOException {
		requireOutput(channel);
		if (writeCompactBand(channel, peqIndex, null, null, q, null, null)) return;
		setOutputPeqQRaw(channel, peqIndex, filterCodecs.get().q().doubleToRaw(q));
	}

	void setOutputPeqGain(DspChannel channel, int peqIndex, double gainDb) throws IOException {
		requireOutput(channel);
		if (writeCompactBand(channel, peqIndex, gainDb, null, null, null, null)) return;
		verify(Operation.OUTPUT_PEQ, channel, "Output PEQ");
		PeqBandState resolved = requireKnownOutputPeqBand(channel, peqIndex);
		FilterCodecs codecs = filterCodecs.get();
		double normalizedGain = DspCodecRegistry.peqGain()
				.rawToDouble(DspCodecRegistry.peqGain().doubleToRaw(gainDb));

		writeBand(channel, peqIndex, normalizedGain, resolved.frequencyHz(),
				resolved.qSelector(codecs.q()), resolved.filterType(), resolved.bypass(), codecs);
	}

	void setOutputPeqType(DspChannel channel, int peqIndex, PeqFilterType filterType) throws IOException {
		requireOutput(channel);
		if (compactProfile() != null && writeCompactBand(channel, peqIndex, null, null, null, requireType(filterType), null)) return;
		verify(Operation.OUTPUT_PEQ, channel, "Output PEQ");
		PeqBandState resolved = requireKnownOutputPeqBand(channel, peqIndex);
		FilterCodecs codecs = filterCodecs.get();

		writeBand(channel, peqIndex, resolved.gainDb(), resolved.frequencyHz(),
				resolved.qSelector(codecs.q()), filterType, resolved.bypass(), codecs);
	}

	void setOutputPeq(
			DspChannel channel,
			int peqIndex,
			PeqFilterType filterType,
			double frequencyHz,
			double q,
			double gainDb
	) throws IOException {
		requireOutput(channel);
		if (compactProfile() != null && writeCompactBand(channel, peqIndex, gainDb, frequencyHz, q,
				requireType(filterType), null)) return;
		verify(Operation.OUTPUT_PEQ, channel, "Output PEQ");
		boolean bypass = requireKnownOutputPeqBypass(channel, peqIndex);
		setOutputPeq(channel, peqIndex, filterType, frequencyHz, q, gainDb, bypass);
	}

	void setOutputPeq(
			DspChannel channel,
			int peqIndex,
			PeqFilterType filterType,
			double frequencyHz,
			double q,
			double gainDb,
			boolean bypass
	) throws IOException {
		requireOutput(channel);
		if (compactProfile() != null && writeCompactBand(channel, peqIndex, gainDb, frequencyHz, q,
				requireType(filterType), bypass)) return;
		verify(Operation.OUTPUT_PEQ, channel, "Output PEQ");
		if (peqIndex < 1 || peqIndex > 9) {
			throw new IllegalArgumentException("PEQ index must be in range 1..9");
		}

		FilterCodecs codecs = filterCodecs.get();
		double normalizedFrequencyHz = normalize(codecs.frequency(), frequencyHz);
		int qSelector = codecs.q().doubleToRaw(q);
		double normalizedGain = DspCodecRegistry.peqGain()
				.rawToDouble(DspCodecRegistry.peqGain().doubleToRaw(gainDb));

		writeBand(channel, peqIndex, normalizedGain, normalizedFrequencyHz,
				qSelector, filterType, bypass, codecs);
	}

	void setOutputPeqBypass(DspChannel channel, int peqIndex, boolean bypass) throws IOException {
		requireOutput(channel);
		if (writeCompactBand(channel, peqIndex, null, null, null, null, bypass)) return;
		verify(Operation.OUTPUT_PEQ, channel, "Output PEQ");
		PeqBandState resolved = requireKnownOutputPeqBand(channel, peqIndex);
		FilterCodecs codecs = filterCodecs.get();

		writeBand(channel, peqIndex, resolved.gainDb(), resolved.frequencyHz(),
				resolved.qSelector(codecs.q()), resolved.filterType(), bypass, codecs);
	}

	void setInputPeq(
			DspChannel channel,
			int peqIndex,
			PeqFilterType filterType,
			double frequencyHz,
			double q,
			double gainDb,
			boolean bypass
	) throws IOException {
		requireInput(channel);
		if (compactProfile() != null && writeCompactBand(channel, peqIndex, gainDb, frequencyHz, q,
				requireType(filterType), bypass)) return;
		verify(Operation.INPUT_PEQ, channel, "Input PEQ");
		checkInputPeqIndex(peqIndex);

		FilterCodecs codecs = filterCodecs.get();
		double normalizedFrequencyHz = normalize(codecs.frequency(), frequencyHz);
		int qSelector = codecs.q().doubleToRaw(q);
		double normalizedGain = DspCodecRegistry.peqGain()
				.rawToDouble(DspCodecRegistry.peqGain().doubleToRaw(gainDb));

		writeBand(channel, peqIndex, normalizedGain, normalizedFrequencyHz, qSelector,
				filterType, bypass, codecs);
	}

	void setInputPeqGain(DspChannel channel, int peqIndex, double gainDb) throws IOException {
		requireInput(channel);
		if (writeCompactBand(channel, peqIndex, gainDb, null, null, null, null)) return;
		verify(Operation.INPUT_PEQ, channel, "Input PEQ");
		checkInputPeqIndex(peqIndex);
		PeqBandState resolved = requireKnownInputPeqBand(channel, peqIndex);
		FilterCodecs codecs = filterCodecs.get();
		double normalizedGain = DspCodecRegistry.peqGain()
				.rawToDouble(DspCodecRegistry.peqGain().doubleToRaw(gainDb));

		writeBand(channel, peqIndex, normalizedGain, resolved.frequencyHz(),
				resolved.qSelector(codecs.q()), resolved.filterType(), resolved.bypass(), codecs);
	}

	void setInputPeqFrequency(DspChannel channel, int peqIndex, double frequencyHz) throws IOException {
		requireInput(channel);
		if (writeCompactBand(channel, peqIndex, null, frequencyHz, null, null, null)) return;
		verify(Operation.INPUT_PEQ, channel, "Input PEQ");
		checkInputPeqIndex(peqIndex);
		PeqBandState resolved = requireKnownInputPeqBand(channel, peqIndex);
		FilterCodecs codecs = filterCodecs.get();
		double normalizedFrequencyHz = normalize(codecs.frequency(), frequencyHz);

		writeBand(channel, peqIndex, resolved.gainDb(), normalizedFrequencyHz,
				resolved.qSelector(codecs.q()), resolved.filterType(), resolved.bypass(), codecs);
	}

	void setInputPeqQ(DspChannel channel, int peqIndex, double q) throws IOException {
		requireInput(channel);
		if (writeCompactBand(channel, peqIndex, null, null, q, null, null)) return;
		verify(Operation.INPUT_PEQ, channel, "Input PEQ");
		checkInputPeqIndex(peqIndex);
		PeqBandState resolved = requireKnownInputPeqBand(channel, peqIndex);
		FilterCodecs codecs = filterCodecs.get();
		int qSelector = codecs.q().doubleToRaw(q);

		writeBand(channel, peqIndex, resolved.gainDb(), resolved.frequencyHz(),
				qSelector, resolved.filterType(), resolved.bypass(), codecs);
	}

	void setInputPeqType(DspChannel channel, int peqIndex, PeqFilterType filterType) throws IOException {
		requireInput(channel);
		if (compactProfile() != null && writeCompactBand(channel, peqIndex, null, null, null, requireType(filterType), null)) return;
		verify(Operation.INPUT_PEQ, channel, "Input PEQ");
		checkInputPeqIndex(peqIndex);
		PeqBandState resolved = requireKnownInputPeqBand(channel, peqIndex);
		FilterCodecs codecs = filterCodecs.get();

		writeBand(channel, peqIndex, resolved.gainDb(), resolved.frequencyHz(),
				resolved.qSelector(codecs.q()), filterType, resolved.bypass(), codecs);
	}

	void setInputPeqBypass(DspChannel channel, int peqIndex, boolean bypass) throws IOException {
		requireInput(channel);
		if (writeCompactBand(channel, peqIndex, null, null, null, null, bypass)) return;
		verify(Operation.INPUT_PEQ, channel, "Input PEQ");
		checkInputPeqIndex(peqIndex);
		PeqBandState resolved = requireKnownInputPeqBand(channel, peqIndex);
		FilterCodecs codecs = filterCodecs.get();

		writeBand(channel, peqIndex, resolved.gainDb(), resolved.frequencyHz(),
				resolved.qSelector(codecs.q()), resolved.filterType(), bypass, codecs);
	}

	void setAllPeqBypass(boolean bypass) throws IOException {
        if (compactProfile() != null) {
            throw new UnsupportedDspOperationException("Compact PEQ supports individual band edits");
        }
		List<DspChannel> inputs = List.of(
				DspChannel.IN_A, DspChannel.IN_B, DspChannel.IN_C, DspChannel.IN_D);
		List<DspChannel> outputs = List.of(
				DspChannel.OUT_1, DspChannel.OUT_2, DspChannel.OUT_3, DspChannel.OUT_4,
				DspChannel.OUT_5, DspChannel.OUT_6, DspChannel.OUT_7, DspChannel.OUT_8);

		for (DspChannel input : inputs) {
			verify(Operation.INPUT_PEQ, input, "Input PEQ");
			for (int peqIndex = 1; peqIndex <= 8; peqIndex++) {
				requireKnownInputPeqBand(input, peqIndex);
			}
		}
		for (DspChannel output : outputs) {
			verify(Operation.OUTPUT_PEQ, output, "Output PEQ");
			for (int peqIndex = 1; peqIndex <= 9; peqIndex++) {
				requireKnownOutputPeqBand(output, peqIndex);
			}
		}

		for (DspChannel input : inputs) {
			for (int peqIndex = 1; peqIndex <= 8; peqIndex++) {
				setInputPeqBypass(input, peqIndex, bypass);
			}
		}
		for (DspChannel output : outputs) {
			for (int peqIndex = 1; peqIndex <= 9; peqIndex++) {
				setOutputPeqBypass(output, peqIndex, bypass);
			}
		}
	}

	void setInputGeq(DspChannel channel, int bandIndex, double gainDb) throws IOException {
		requireInput(channel);
		verify(Operation.INPUT_GEQ, channel, "Input GEQ");
		checkInputGeqBandIndex(bandIndex);

		double normalizedGain = DspCodecRegistry.peqGain().rawToDouble(DspCodecRegistry.geqGainToRaw(gainDb));
		double frequencyHz = requireKnownInputGeqFrequency(bandIndex);

		client().setInputGeq(inputNumber(channel), bandIndex, normalizedGain);
		state.markInputGeqBand(channel, bandIndex, normalizedGain, frequencyHz, "tx");
	}

    private ClassicMeterOnlyProfile compactProfile() {
        var profile = ClassicMeterOnlyProfile.forVersion(controller.deviceVersion());
        return profile != null && profile.supportsCompactPeq() ? profile : null;
    }

    private boolean writeCompactBand(DspChannel channel, int band, Double gainDb, Double frequencyHz,
                                     Double q, PeqFilterType type, Boolean bypass) throws IOException {
        if (compactProfile() == null) return false;
        var codecs = filterCodecs.get();
        var gain = compactGainRaw(gainDb);
        var frequency = compactRaw(frequencyHz, codecs.frequency(), CompactPeq.MAX_FREQUENCY, "frequency");
        var quality = compactRaw(q, codecs.q(), CompactPeq.MAX_Q, "Q");
        controller.writeCompactPeq(channel, band, old -> new CompactPeq.Band(
                gain == null ? old.gain() : gain,
                frequency == null ? old.frequency() : frequency,
                quality == null ? old.q() : quality,
                type == null ? old.type() : type.rawValue(),
                bypass == null ? old.bypass() : bypass));
        return true;
    }

    private static Integer compactGainRaw(Double db) {
        if (db == null) return null;
        if (!Double.isFinite(db) || db < -12.0 || db > 12.0) {
            throw new IllegalArgumentException("PEQ gain is outside the compact editor range");
        }
        return DspCodecRegistry.peqGain().doubleToRaw(db);
    }

    private static Integer compactRaw(Double value, ValueCodec codec, int max, String field) {
        if (value == null) return null;
        if (!Double.isFinite(value) || value < codec.rawToDouble(0) || value > codec.rawToDouble(max)) {
            throw new IllegalArgumentException("PEQ " + field + " is outside the compact editor range");
        }
        return codec.doubleToRaw(value);
    }

    private static PeqFilterType requireType(PeqFilterType type) {
        if (type == null) throw new IllegalArgumentException("PEQ filter type is missing");
        return type;
    }

	private void writeBand(DspChannel channel, int band, double gainDb, double frequencyHz, int rawQ,
			PeqFilterType type, boolean bypass, FilterCodecs codecs) throws IOException {
		double q = codecs.q().rawToDouble(rawQ);
		client().sendPayload(DspProtocol.buildPeqWithQSelector(
				channel, band, gainDb, frequencyHz, rawQ, type, bypass, codecs));
		if (channel.index() < 4) {
			state.markInputPeqBand(channel, band, gainDb, frequencyHz, q, rawQ, type, bypass, "tx");
		} else {
			state.markOutputPeqBand(channel, band, gainDb, frequencyHz, q, rawQ, type, bypass, "tx");
		}
	}

	private static double normalize(ValueCodec codec, double value) {
		return codec.rawToDouble(codec.doubleToRaw(value));
	}

	private DspClient client() {
		return clientSupplier.get();
	}

	private DspLibrary library() {
		return librarySupplier.get();
	}

	private void verify(Operation operation, DspChannel channel, String label) {
		writeVerifier.require(operation, channel, label);
	}

	private PeqBandState requireKnownOutputPeqBand(DspChannel channel, int peqIndex) {
		if (peqIndex < 1 || peqIndex > 9) {
			throw new IllegalArgumentException("PEQ index must be in range 1..9");
		}

		PeqBandState existing = state.outputPeq(channel).band(peqIndex);
		if (existing == null || existing.gainDb() == null || existing.frequencyHz() == null
				|| existing.q() == null || existing.bypass() == null) {
			throw new IllegalStateException(OUTPUT_PEQ_INCOMPLETE_MESSAGE);
		}

		PeqFilterType resolvedFilterType = existing.filterType();
		boolean typeConfirmed = existing.typeConfirmedFromDevice();
		String typeSource = existing.lastTypeUpdateSource();
		if (resolvedFilterType == null) {
			OutputPeqBandDefaults defaults = library().outputPeqDefault(peqIndex);
			if (defaults != null) {
				resolvedFilterType = defaults.filterType();
				typeConfirmed = false;
				typeSource = "library-default";
			}
		}
		if (resolvedFilterType == null) {
			throw new IllegalStateException(OUTPUT_PEQ_INCOMPLETE_MESSAGE);
		}

		PeqBandState resolved = new PeqBandState(peqIndex);
		resolved.updateGain(existing.gainDb(), existing.lastGainUpdateSource(), existing.gainConfirmedFromDevice());
		resolved.updateFrequency(existing.frequencyHz(), existing.lastFrequencyUpdateSource(),
				existing.frequencyConfirmedFromDevice());
		resolved.updateQ(existing.q(), existing.rawQ(), existing.lastQUpdateSource(), existing.qConfirmedFromDevice());
		resolved.updateFilterType(resolvedFilterType, typeSource, typeConfirmed);
		resolved.updateBypass(existing.bypass(), existing.lastBypassUpdateSource(),
				existing.bypassConfirmedFromDevice());
		return resolved;
	}

	private boolean requireKnownOutputPeqBypass(DspChannel channel, int peqIndex) {
		if (peqIndex < 1 || peqIndex > 9) {
			throw new IllegalArgumentException("PEQ index must be in range 1..9");
		}
		PeqBandState existing = state.outputPeq(channel).band(peqIndex);
		if (existing == null || existing.bypass() == null) {
			throw new IllegalStateException(OUTPUT_PEQ_INCOMPLETE_MESSAGE);
		}
		return existing.bypass();
	}

	private PeqBandState requireKnownInputPeqBand(DspChannel channel, int peqIndex) {
		checkInputPeqIndex(peqIndex);
		PeqBandState existing = state.inputPeq(channel).band(peqIndex);
		if (existing == null || existing.gainDb() == null || existing.frequencyHz() == null
				|| existing.q() == null || existing.filterType() == null || existing.bypass() == null) {
			throw new IllegalStateException(INPUT_PEQ_INCOMPLETE_MESSAGE);
		}
		return existing;
	}

	private double requireKnownInputGeqFrequency(int bandIndex) {
		Double frequencyHz = library().inputGeqBandFrequency(bandIndex);
		if (frequencyHz == null) {
			throw new IllegalStateException("Input GEQ band frequency is unknown for band " + bandIndex);
		}
		return frequencyHz;
	}

	private static void requireOutput(DspChannel channel) {
		if (channel == null || channel.index() < 4 || channel.index() > 11) {
			throw new IllegalArgumentException("PEQ write is only supported for output channels Out1..Out8");
		}
	}

	private static void requireInput(DspChannel channel) {
		if (channel == null || channel.index() < 0 || channel.index() > 3) {
			throw new IllegalArgumentException("Input channel required: InA..InD");
		}
	}

	private static int inputNumber(DspChannel channel) {
		return channel.index();
	}

	private static void checkInputPeqIndex(int peqIndex) {
		if (peqIndex < 1 || peqIndex > 8) {
			throw new IllegalArgumentException("Input PEQ index must be in range 1..8");
		}
	}

	private static void checkInputGeqBandIndex(int bandIndex) {
		if (bandIndex < 1 || bandIndex > 31) {
			throw new IllegalArgumentException(INPUT_GEQ_RANGE_MESSAGE);
		}
	}
}
