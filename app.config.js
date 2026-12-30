const IS_DEV = process.env.APP_VARIANT === 'development';

// Release blocks all 5 unnecessary permissions.
// Development keeps INTERNET so Metro bundler can connect.
const blockedPermissions = IS_DEV
  ? [
      'android.permission.SYSTEM_ALERT_WINDOW',
      'android.permission.READ_EXTERNAL_STORAGE',
      'android.permission.WRITE_EXTERNAL_STORAGE',
      'android.permission.VIBRATE',
    ]
  : [
      'android.permission.SYSTEM_ALERT_WINDOW',
      'android.permission.READ_EXTERNAL_STORAGE',
      'android.permission.WRITE_EXTERNAL_STORAGE',
      'android.permission.INTERNET',
      'android.permission.VIBRATE',
    ];

export default {
  expo: {
    name: IS_DEV ? 'Bing Recorder (Dev)' : 'Bing Recorder',
    slug: 'android-action-recorder',
    version: '1.0.0',
    platforms: ['android'],
    icon: './assets/launcher-icon.png',
    android: {
      package: IS_DEV
        ? 'com.authorizedtesting.actionrecorder.dev'
        : 'com.authorizedtesting.actionrecorder',
      allowBackup: false,
      adaptiveIcon: {
        foregroundImage: './assets/launcher-foreground.png',
        backgroundColor: '#132723',
      },
      versionCode: 3,
      // Android 11 is the minimum supported version.
      minSdkVersion: 30,
      blockedPermissions,
    },
    extra: {
      eas: {
        projectId: '71bb3e54-555b-4cec-a6ea-236a4d1d6975',
      },
    },
    owner: 'dasun870',
  },
};
