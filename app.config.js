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
    name: IS_DEV ? 'Action Recorder (Dev)' : 'Action Recorder',
    slug: 'android-action-recorder',
    version: '1.0.0',
    platforms: ['android'],
    android: {
      package: IS_DEV
        ? 'com.authorizedtesting.actionrecorder.dev'
        : 'com.authorizedtesting.actionrecorder',
      allowBackup: false,
      versionCode: 2,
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
