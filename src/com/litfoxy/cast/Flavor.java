package com.litfoxy.cast;
/** Build flavor, rewritten by build.sh per APK. Default = Phone. */
final class Flavor {
    static final boolean IS_TV = false;
    static final String UPDATE_JSON_URL =
        "https://raw.githubusercontent.com/littlefoxy067/foxy-cast/main/version-phone.json";
    private Flavor() {}
}
