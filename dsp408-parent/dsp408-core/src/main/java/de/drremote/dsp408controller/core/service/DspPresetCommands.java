package de.drremote.dsp408controller.core.service;

import java.io.IOException;
import java.util.function.Supplier;

import de.drremote.dsp408controller.core.net.DspClient;

/** Owns preset name, load and store commands. */
final class DspPresetCommands {
	private final Supplier<DspClient> clientSupplier;
	private final Object firWriteLock;

	DspPresetCommands(Supplier<DspClient> clientSupplier, Object firWriteLock) {
		this.clientSupplier = clientSupplier;
		this.firWriteLock = firWriteLock;
	}

	void readName(int presetIndex) throws IOException {
		client().readPresetName(presetIndex);
	}

	void load(DspParameterSession session, int presetIndex) throws IOException {
		synchronized (firWriteLock) {
			session.loadPreset(presetIndex);
		}
	}

	void setName(String name) throws IOException {
		DspClient target = client();
		synchronized (firWriteLock) {
			target.setPresetName(name);
		}
	}

	String storeDsp408PresetAndReadName(DspParameterSession session, int userSlot, String name)
			throws IOException {
		synchronized (firWriteLock) {
			return session.storeDsp408PresetAndReadName(userSlot, name);
		}
	}

	void store(int presetIndex) throws IOException {
		DspClient target = client();
		synchronized (firWriteLock) {
			target.storePreset(presetIndex);
		}
	}

	void store(String slotLabel) throws IOException {
		DspClient target = client();
		synchronized (firWriteLock) {
			target.storePreset(slotLabel);
		}
	}

	private DspClient client() {
		return clientSupplier.get();
	}
}
