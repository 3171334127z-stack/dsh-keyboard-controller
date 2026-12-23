/**
 * Detects which DSH Android host runtime environment the plugin is executing inside,
 * using only non-secret environment variable presence (never probing unauthorized tokens
 * or other apps' private endpoints).
 */
export function detectDshHostEnvironment(env = process.env) {
  const hasDshBridgeFd = Boolean(env.DSH_BRIDGE_FD && String(env.DSH_BRIDGE_FD).trim().length > 0)
  const hasDshForAndroid = Boolean(env.DSH_IMAGE_PORT || env.DSH_EXEC_TOKEN)
  const hasAndroidPackage = Boolean(env.DSH_ANDROID_PACKAGE && String(env.DSH_ANDROID_PACKAGE).trim().length > 0)
  const isTermux = Boolean(env.TERMUX_VERSION || (env.PREFIX && env.PREFIX.includes('com.termux')))
  const platform = process.platform

  let hostType = 'desktop_or_server'
  if (hasDshBridgeFd && hasAndroidPackage) {
    hostType = 'dsh-android-native'
  } else if (hasDshForAndroid) {
    hostType = 'dsh-for-android'
  } else if (isTermux) {
    hostType = 'termux'
  } else if (platform === 'android' || env.DSH_ANDROID_LOCALE) {
    hostType = 'dsha_or_android_container'
  }

  return {
    hostType,
    platform,
    nodeVersion: process.version,
    dshHomeConfigured: Boolean(env.DSH_HOME),
    signals: {
      hasDshBridgeFd,
      hasDshForAndroid,
      hasAndroidPackage,
      isTermux,
    },
    apiNotes: {
      officialDshKeyboardApi: false,
      note: 'DeepSeek Harness core does not expose a native Android keyboard API; this plugin connects to the local DSH Keyboard Controller companion AccessibilityService.',
    },
  }
}
