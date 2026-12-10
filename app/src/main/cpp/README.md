# Native audio frontend

`tensorflow/lite/experimental/microfrontend/lib/` is TensorFlow's micro audio frontend (Apache 2.0,
see `LICENSE-tensorflow-microfrontend.txt`), as packaged by rhasspy/pymicro-features. `kissfft/` is
KISS FFT by Mark Borgerding (BSD-3-Clause). Together they produce the exact 40-channel features the
microWakeWord models were trained on. `microfrontend_jni.cpp` exposes them to Kotlin.
