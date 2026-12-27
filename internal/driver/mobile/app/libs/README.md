# Android scanner dependencies

`zxing-core-3.5.3.jar` is the pure-Java ZXing core (`com.google.zxing:core:3.5.3`,
Apache-2.0) used by `CameraController.java` to decode QR codes from camera
preview frames on a background thread.

It is compiled into the Android `classes.dex` by
`cmd/fyne/internal/mobile/gendex/gendex.go` (javac classpath + d8/dx input).
To update it, replace this jar and re-run `go generate` in
`cmd/fyne/internal/mobile` (requires `ANDROID_HOME` and `javac`).
