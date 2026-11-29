package de.drremote.dsp408controller.core.service;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

import de.drremote.dsp408controller.core.codec.DspCodecRegistry;
import de.drremote.dsp408controller.core.library.ClassicMeterOnlyProfile;
import de.drremote.dsp408controller.core.library.CompactMatrix;
import de.drremote.dsp408controller.core.net.DspClient;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.protocol.DspProtocol;
import de.drremote.dsp408controller.core.state.DspState;

/** Owns matrix route selection and crosspoint gain writes. */
final class DspMatrixCommands {
	private final DspController controller;
	private final DspState state;
	private final Supplier<DspClient> clientSupplier;

	DspMatrixCommands(DspController controller, DspState state, Supplier<DspClient> clientSupplier) {
		this.controller = controller;
		this.state = state;
		this.clientSupplier = clientSupplier;
	}

	void setRoute(DspChannel output, DspChannel input) throws IOException {
		setRoutes(output, List.of(input));
	}

	byte[] setRoutes(DspChannel output, Collection<DspChannel> inputs) throws IOException {
		requireOutput(output);
		if (inputs == null) {
			throw new IllegalArgumentException("Matrix inputs are required");
		}
		for (DspChannel input : inputs) {
			requireInput(input);
		}
        if (isCompactMatrix()) {
            int mask = 0;
            for (DspChannel input : inputs) {
                requireCompactInput(input);
                mask |= 1 << input.index();
            }
            return controller.writeCompactMatrix(output, new CompactMatrix.Edit(null, mask));
        }
		client().setMatrixRoutes(output, inputs);
		state.markMatrixRoutes(output, inputs);
        return DspProtocol.buildMatrixRoutes(output, inputs);
	}

	byte[] setCrosspointGain(DspChannel output, DspChannel input, double db) throws IOException {
		requireOutput(output);
		requireInput(input);

        if (isCompactMatrix()) {
            requireCompactInput(input);
            if (!Double.isFinite(db) || db < -60 || db > 0) {
                throw new IllegalArgumentException("Compact matrix crosspoint gain must be within -60..0 dB");
            }
            return controller.writeCompactMatrix(output, new CompactMatrix.Edit(input, editorV105GainRaw(db)));
        }

		double clamped = Math.max(-60.0, Math.min(0.0, db));
		byte[] payload;
		double cachedDb = clamped;
		DspClient client = client();
		if ("DSP408 V0104".equals(controller.deviceVersion())) {
			int raw = editorV105GainRaw(clamped);
			payload = DspProtocol.buildMatrixCrosspointGainRaw(output, input, raw);
			cachedDb = DspCodecRegistry.gain().rawToDouble(raw);
		} else {
			payload = DspProtocol.buildMatrixCrosspointGain(output, input, clamped);
		}
		if (!client.sendPayload(payload)) {
			throw new CancellationException("DSP matrix gain write was superseded before transmission");
		}
		state.markMatrixCrosspointGain(output, input, cachedDb);
		return payload;
	}

	private static int editorV105GainRaw(double db) {
		// The editor truncates tenths, then uses signed integer division below -20 dB.
		int tenths = BigDecimal.valueOf(db).movePointRight(1).intValue();
		int position = tenths < -200 ? (tenths + 200) / 5 - 200 : tenths;
		return position + 280;
	}

    private boolean isCompactMatrix() {
        var profile = ClassicMeterOnlyProfile.forVersion(controller.deviceVersion());
        return profile != null && profile.supportsCompactMatrix();
    }

    private static void requireCompactInput(DspChannel input) {
        if (!CompactMatrix.INPUTS.contains(input)) {
            throw new IllegalArgumentException("Compact matrix input must be InA or InB");
        }
    }

	private DspClient client() {
		return clientSupplier.get();
	}

	private static void requireOutput(DspChannel channel) {
		if (channel == null || channel.index() < 4 || channel.index() > 11) {
			throw new IllegalArgumentException("Output channel required: Out1..Out8");
		}
	}

	private static void requireInput(DspChannel channel) {
		if (channel == null || channel.index() < 0 || channel.index() > 3) {
			throw new IllegalArgumentException("Input channel required: InA..InD");
		}
	}
}
