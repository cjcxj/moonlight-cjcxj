# p2p.aar

Not checked in. Build it from the p2p repository (https://github.com/cjcxj/p2p)
after any change to its `sdk/` package:

    gomobile bind -target=android/arm64 -androidapi 24 -o <this-repo>/app/libs/p2p.aar ./sdk

The app only ships the arm64-v8a ABI (see `supportedAbis` in app/build.gradle).
