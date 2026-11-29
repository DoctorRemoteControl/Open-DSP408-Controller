# Protocol Spec Status

`DspLib-408.json` and `DspLib-408-fir.json` are the canonical DSP408Controller protocol and field-library standards.

- [`DspLib-408.json`](DspLib-408.json) is the common DSP408 protocol library
  and the baseline for shared features.
- [`DspLib-408-fir.json`](DspLib-408-fir.json) has the same format and adds
  FIR408-specific features.

DSP408 V0104 returns 29 parameter blocks through `0x1C`. The final block
contains 48 data bytes. FIR408 V0113P returns 32 blocks through `0x1F` and
the final block contains six data bytes. The preceding blocks carry 50 bytes
on both profiles. A complete DSP408 V0104 matrix gain word above 280 has
unknown meaning. Readback retains the raw word and marks it unconfirmed.

See the [FIR408 trust audit](FIR408-TRUST-AUDIT.md) for readback evidence
and write restrictions.

For new implementation work, keep shared DSP408/FIR408 features compatible between both files. Put FIR-only commands and fields only in `DspLib-408-fir.json`.
