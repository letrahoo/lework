#import <Cocoa/Cocoa.h>
#import <UserNotifications/UserNotifications.h>
#import <dispatch/dispatch.h>
#import <jni.h>
#import <stdint.h>

static JavaVM *g_notifyJvm = NULL;
static jclass g_notifyBridgeClass = NULL;
static jmethodID g_onPermissionMethod = NULL;
static jmethodID g_onDeliveryMethod = NULL;
static jmethodID g_onClickMethod = NULL;

static BOOL hasAppBundleIdentifier(void) {
    NSString *bundleId = [[NSBundle mainBundle] bundleIdentifier];
    return bundleId != nil && [bundleId length] > 0;
}

static NSString *nsStringFromJString(JNIEnv *env, jstring value) {
    if (value == NULL) {
        return nil;
    }
    const jchar *utf = (*env)->GetStringChars(env, value, NULL);
    if (utf == NULL) {
        return nil;
    }
    NSString *result = [NSString stringWithCharacters:utf length:(NSUInteger)(*env)->GetStringLength(env, value)];
    (*env)->ReleaseStringChars(env, value, utf);
    return result;
}

static void invokeJavaCallback(void (^block)(JNIEnv *env, jclass bridgeClass)) {
    if (g_notifyJvm == NULL || g_notifyBridgeClass == NULL) {
        return;
    }
    JNIEnv *env = NULL;
    BOOL didAttach = NO;
    jint state = (*g_notifyJvm)->GetEnv(g_notifyJvm, (void **)&env, JNI_VERSION_1_8);
    if (state == JNI_EDETACHED) {
        if ((*g_notifyJvm)->AttachCurrentThreadAsDaemon(g_notifyJvm, (void **)&env, NULL) == JNI_OK) {
            didAttach = YES;
        }
    }
    if (env != NULL) {
        block(env, g_notifyBridgeClass);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
    }
    if (didAttach) {
        (*g_notifyJvm)->DetachCurrentThread(g_notifyJvm);
    }
}

static void notifyPermissionResult(jlong reqId, jint code) {
    invokeJavaCallback(^(JNIEnv *env, jclass bridgeClass) {
        if (g_onPermissionMethod != NULL) {
            (*env)->CallStaticVoidMethod(env, bridgeClass, g_onPermissionMethod, reqId, code);
        }
    });
}

static void notifyDeliveryResult(jlong reqId, BOOL ok, NSString *errorMessage) {
    invokeJavaCallback(^(JNIEnv *env, jclass bridgeClass) {
        if (g_onDeliveryMethod != NULL) {
            jstring jErr = errorMessage != nil ? (*env)->NewStringUTF(env, [errorMessage UTF8String]) : NULL;
            (*env)->CallStaticVoidMethod(
                env,
                bridgeClass,
                g_onDeliveryMethod,
                reqId,
                ok ? JNI_TRUE : JNI_FALSE,
                jErr
            );
            if (jErr != NULL) {
                (*env)->DeleteLocalRef(env, jErr);
            }
        }
    });
}

static void notifyClickDeepLink(NSString *deepLink) {
    invokeJavaCallback(^(JNIEnv *env, jclass bridgeClass) {
        if (g_onClickMethod != NULL) {
            jstring jLink = deepLink != nil ? (*env)->NewStringUTF(env, [deepLink UTF8String]) : NULL;
            (*env)->CallStaticVoidMethod(env, bridgeClass, g_onClickMethod, jLink);
            if (jLink != NULL) {
                (*env)->DeleteLocalRef(env, jLink);
            }
        }
    });
}

@interface LeworkMacNotificationDelegate : NSObject <UNUserNotificationCenterDelegate>
@end

@implementation LeworkMacNotificationDelegate

- (void)userNotificationCenter:(UNUserNotificationCenter *)center
       willPresentNotification:(UNNotification *)notification
         withCompletionHandler:(void (^)(UNNotificationPresentationOptions options))completionHandler {
    (void)center;
    (void)notification;
    if (@available(macOS 11.0, *)) {
        completionHandler(
            UNNotificationPresentationOptionBanner |
            UNNotificationPresentationOptionSound |
            UNNotificationPresentationOptionList
        );
    } else {
        completionHandler(UNNotificationPresentationOptionAlert | UNNotificationPresentationOptionSound);
    }
}

- (void)userNotificationCenter:(UNUserNotificationCenter *)center
didReceiveNotificationResponse:(UNNotificationResponse *)response
         withCompletionHandler:(void (^)(void))completionHandler {
    (void)center;
    NSDictionary *userInfo = response.notification.request.content.userInfo;
    NSString *deepLink = nil;
    id rawLink = userInfo[@"deepLink"];
    if ([rawLink isKindOfClass:[NSString class]]) {
        deepLink = (NSString *)rawLink;
    }
    dispatch_async(dispatch_get_main_queue(), ^{
        [NSApp unhideWithoutActivation];
        [NSApp activateIgnoringOtherApps:YES];
    });
    notifyClickDeepLink(deepLink);
    completionHandler();
}

@end

static LeworkMacNotificationDelegate *g_notifyDelegate = nil;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_notifyJvm = vm;
    return JNI_VERSION_1_8;
}

JNIEXPORT jboolean JNICALL Java_dev_lework_desktop_MacNotificationBridge_nativeInitialize(
    JNIEnv *env,
    jclass clazz
) {
    if (!hasAppBundleIdentifier()) {
        return JNI_FALSE;
    }

    jmethodID permMethod = (*env)->GetStaticMethodID(env, clazz, "onNativePermissionResult", "(JI)V");
    jmethodID delivMethod = (*env)->GetStaticMethodID(env, clazz, "onNativeDeliveryResult", "(JZLjava/lang/String;)V");
    jmethodID clickMethod = (*env)->GetStaticMethodID(env, clazz, "onNativeNotificationClicked", "(Ljava/lang/String;)V");
    if (permMethod == NULL || delivMethod == NULL || clickMethod == NULL) {
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
        return JNI_FALSE;
    }

    jclass globalClazz = (jclass)(*env)->NewGlobalRef(env, clazz);
    if (globalClazz == NULL) {
        return JNI_FALSE;
    }

    jclass oldClazz = g_notifyBridgeClass;
    g_notifyBridgeClass = globalClazz;
    g_onPermissionMethod = permMethod;
    g_onDeliveryMethod = delivMethod;
    g_onClickMethod = clickMethod;
    if (oldClazz != NULL) {
        (*env)->DeleteGlobalRef(env, oldClazz);
    }

    dispatch_async(dispatch_get_main_queue(), ^{
        if (g_notifyDelegate == nil) {
            g_notifyDelegate = [[LeworkMacNotificationDelegate alloc] init];
        }
        UNUserNotificationCenter *center = [UNUserNotificationCenter currentNotificationCenter];
        center.delegate = g_notifyDelegate;
    });

    return JNI_TRUE;
}

// Return codes: 0 = not_determined, 1 = granted, 2 = denied, 3 = unsupported
JNIEXPORT void JNICALL Java_dev_lework_desktop_MacNotificationBridge_nativeQueryPermission(
    JNIEnv *env,
    jclass clazz,
    jlong reqId
) {
    (void)env;
    (void)clazz;
    if (!hasAppBundleIdentifier()) {
        notifyPermissionResult(reqId, 3);
        return;
    }
    UNUserNotificationCenter *center = [UNUserNotificationCenter currentNotificationCenter];
    [center getNotificationSettingsWithCompletionHandler:^(UNNotificationSettings *settings) {
        jint code = 0;
        switch (settings.authorizationStatus) {
            case UNAuthorizationStatusAuthorized:
            case UNAuthorizationStatusProvisional:
                code = 1;
                break;
            case UNAuthorizationStatusDenied:
                code = 2;
                break;
            case UNAuthorizationStatusNotDetermined:
            default:
                code = 0;
                break;
        }
        notifyPermissionResult(reqId, code);
    }];
}

JNIEXPORT void JNICALL Java_dev_lework_desktop_MacNotificationBridge_nativeRequestPermission(
    JNIEnv *env,
    jclass clazz,
    jlong reqId
) {
    (void)env;
    (void)clazz;
    if (!hasAppBundleIdentifier()) {
        notifyPermissionResult(reqId, 3);
        return;
    }
    UNUserNotificationCenter *center = [UNUserNotificationCenter currentNotificationCenter];
    UNAuthorizationOptions options =
        UNAuthorizationOptionAlert | UNAuthorizationOptionSound | UNAuthorizationOptionBadge;
    [center requestAuthorizationWithOptions:options completionHandler:^(BOOL granted, NSError *error) {
        (void)error;
        notifyPermissionResult(reqId, granted ? 1 : 2);
    }];
}

JNIEXPORT void JNICALL Java_dev_lework_desktop_MacNotificationBridge_nativeDeliverNotification(
    JNIEnv *env,
    jclass clazz,
    jlong reqId,
    jstring jId,
    jstring jTitle,
    jstring jSubtitle,
    jstring jBody,
    jstring jDeepLink,
    jboolean urgent
) {
    (void)clazz;
    if (!hasAppBundleIdentifier()) {
        notifyDeliveryResult(reqId, NO, @"unbundled-process");
        return;
    }

    NSString *identifier = nsStringFromJString(env, jId);
    NSString *title = nsStringFromJString(env, jTitle);
    NSString *subtitle = nsStringFromJString(env, jSubtitle);
    NSString *body = nsStringFromJString(env, jBody);
    NSString *deepLink = nsStringFromJString(env, jDeepLink);

    if (identifier == nil || [identifier length] == 0) {
        identifier = [[NSUUID UUID] UUIDString];
    }

    UNMutableNotificationContent *content = [[UNMutableNotificationContent alloc] init];
    content.title = title ?: @"Lework";
    if (subtitle != nil && [subtitle length] > 0) {
        content.subtitle = subtitle;
    }
    content.body = body ?: @"";
    content.sound = [UNNotificationSound defaultSound];
    if (deepLink != nil && [deepLink length] > 0) {
        content.userInfo = @{ @"deepLink": deepLink };
    }
    if (@available(macOS 12.0, *)) {
        content.interruptionLevel = urgent
            ? UNNotificationInterruptionLevelTimeSensitive
            : UNNotificationInterruptionLevelActive;
    }

    UNNotificationRequest *request = [UNNotificationRequest requestWithIdentifier:identifier
                                                                          content:content
                                                                          trigger:nil];
    UNUserNotificationCenter *center = [UNUserNotificationCenter currentNotificationCenter];
    [center addNotificationRequest:request withCompletionHandler:^(NSError *error) {
        if (error != nil) {
            notifyDeliveryResult(reqId, NO, [error localizedDescription]);
        } else {
            notifyDeliveryResult(reqId, YES, nil);
        }
    }];
}
