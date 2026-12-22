#import <Foundation/Foundation.h>
#import <UIKit/UIKit.h>

#import "Plugin.h"
#import "Bridge.h"
#import "Logger.h"

%hook UIViewController

- (void)viewDidLoad {
    %orig;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        ValencedLog(@"[com.example.plugin] Logos hook active (UIViewController viewDidLoad)");
    });
}

%end

%ctor {
    %init;
}

@interface MyExamplePlugin : NSObject <Plugin>
@end

@implementation MyExamplePlugin

- (void)start:(PluginScope *)scope {
    ValencedLog(@"[com.example.plugin] Loaded %@ (%@) in %@",
                scope.manifest.name, scope.manifest.id, [NSBundle mainBundle].bundleIdentifier);

    NSString *assetPath = [scope.pluginDir stringByAppendingPathComponent:@"assets/test.txt"];
    NSString *text = [NSString stringWithContentsOfFile:assetPath encoding:NSUTF8StringEncoding error:nil];
    ValencedLog(@"[com.example.plugin] Reading test.txt from plugin storage: %@", text ?: @"(missing)");

    RegisterNativeMethod(@"com.example.plugin.ping", ^id(NSArray *args) {
        ValencedLog(@"[com.example.plugin] ping(%@)", args);
        return @"pong";
    });

    __weak PluginScope *weakScope = scope;
    RegisterNativeMethod(@"com.example.plugin.alert", ^id(NSArray *args) {
        NSString *title = argString(args, 0, @"");
        NSString *message = argString(args, 1, @"");
        id negativeRaw = argPresent(args, 2);
        NSString *negativeButton = [negativeRaw isKindOfClass:[NSString class]] ? negativeRaw : nil;

        UIViewController *presenter = weakScope.appActivity;
        if (!presenter) {
            ValencedLog(@"[com.example.plugin] alert: no view controller to present from");
            return nil;
        }

        // Bridge handlers run off the main thread. UIKit work goes back to the main queue.
        dispatch_async(dispatch_get_main_queue(), ^{
            UIAlertController *alert = [UIAlertController alertControllerWithTitle:title
                                                                           message:message
                                                                    preferredStyle:UIAlertControllerStyleAlert];
            [alert addAction:[UIAlertAction actionWithTitle:@"OK" style:UIAlertActionStyleDefault handler:nil]];
            if (negativeButton) {
                [alert addAction:[UIAlertAction actionWithTitle:negativeButton style:UIAlertActionStyleCancel handler:nil]];
            }
            [presenter presentViewController:alert animated:YES completion:nil];
        });

        return nil;
    });
}

- (void)stop:(PluginScope *)scope {
    UnregisterNativeMethod(@"com.example.plugin.ping");
    UnregisterNativeMethod(@"com.example.plugin.alert");
    ValencedLog(@"[com.example.plugin] Unloaded %@", scope.manifest.id);
}

@end

// The one symbol the host looks up. No class name in the manifest on iOS:
// the dylib exports this factory directly.
extern "C" __attribute__((visibility("default"))) id<Plugin> ValencedPluginMain(void) {
    return [[MyExamplePlugin alloc] init];
}
