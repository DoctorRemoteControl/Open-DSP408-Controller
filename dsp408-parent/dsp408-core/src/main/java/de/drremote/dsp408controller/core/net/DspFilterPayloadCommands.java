package de.drremote.dsp408controller.core.net;

import java.io.IOException;
import java.util.List;

import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.protocol.DspProtocol;
import de.drremote.dsp408controller.core.protocol.FirFilterType;
import de.drremote.dsp408controller.core.protocol.FirProcessingMode;
import de.drremote.dsp408controller.core.protocol.FirWindowFunction;
import de.drremote.dsp408controller.core.protocol.PeqFilterType;

/** Owns equalizer and FIR payloads. */
final class DspFilterPayloadCommands {
	private final DspPayloadTransport transport;

	DspFilterPayloadCommands(DspPayloadTransport transport) {
		this.transport = transport;
	}

	void setOutputPeq(
			int outputNumber,
			int peqIndex,
			double gainDb,
			double frequencyHz,
			double q,
			PeqFilterType filterType,
			boolean bypass
	) throws IOException {
		send(DspProtocol.buildOutputPeq(
				outputNumber,
				peqIndex,
				gainDb,
				frequencyHz,
				q,
				filterType,
				bypass
		));
	}

	void setInputPeq(
			int inputChannelIndex,
			int peqIndex,
			double gainDb,
			double frequencyHz,
			double q,
			PeqFilterType filterType,
			boolean bypass
	) throws IOException {
		send(DspProtocol.buildInputPeq(
				inputChannelIndex,
				peqIndex,
				gainDb,
				frequencyHz,
				q,
				filterType,
				bypass
		));
	}

	void setInputGeq(int inputChannelIndex, int bandIndex, double gainDb) throws IOException {
		send(DspProtocol.buildInputGeq(inputChannelIndex, bandIndex, gainDb));
	}

	void setFirProcessingMode(DspChannel output, FirProcessingMode mode) throws IOException {
		send(DspProtocol.buildFirProcessingMode(output, mode));
	}

	void setFirGenerator(
			DspChannel output,
			FirFilterType type,
			FirWindowFunction window,
			double highPassFrequencyHz,
			double lowPassFrequencyHz,
			int taps
	) throws IOException {
		send(DspProtocol.buildFirGenerator(
				output,
				type,
				window,
				highPassFrequencyHz,
				lowPassFrequencyHz,
				taps
		));
	}

	void uploadExternalFir(
			DspChannel channel,
			String name,
			double[] coefficients,
			boolean activateInputFir
	) throws IOException {
		List<byte[]> payloads = DspProtocol.buildExternalFirUpload(
				channel,
				name,
				coefficients,
				activateInputFir
		);
		for (byte[] payload : payloads) {
			transport.sendReliable(payload);
		}
	}

	private void send(byte[] payload) throws IOException {
		transport.send(payload);
	}
}
