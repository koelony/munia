# cpal 0.16.0 with a macOS crash fix

This is [cpal 0.16.0](https://github.com/RustAudio/cpal/tree/v0.16.0) (Apache-2.0, see `LICENSE`)
without its examples and dev-dependencies. `../../Cargo.toml` uses it through `[patch.crates-io]`.

**The change:** in `src/host/coreaudio/macos/`, CoreAudio writes sizes through pointers that cpal
made from shared references (`NonNull::from(&data_size)`). The compiler may then assume that the
size stays 0. An optimised build did: it reserved no memory for the list of audio devices, and
CoreAudio crashed the app while writing the list. The pointers now come from `&mut data_size`.

cpal 0.17 has the fix, but its system audio recording needs macOS 14.2 functions, and Munia
supports older versions. Remove this copy once an upgrade starts on those too.
