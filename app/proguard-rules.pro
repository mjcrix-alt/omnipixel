# Everything in the module runs inside SystemUI via Xposed and is looked up by name
# (xposed_init, provider, reflection), so keep our own classes intact.
-keep class com.omnipixel.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-dontwarn de.robv.android.xposed.**

# Hidden framework classes we subclass; provided by the device (compileOnly stubs module).
-dontwarn android.view.CompositionSamplingListener
