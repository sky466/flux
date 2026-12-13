#import <UIKit/UIKit.h>
#import <UniformTypeIdentifiers/UniformTypeIdentifiers.h>

@interface ShareVC : UIViewController
@end

@implementation ShareVC
- (void)viewDidLoad {
    [super viewDidLoad];
    self.view.backgroundColor = [UIColor systemBackgroundColor];
    UILabel *label = [UILabel new];
    label.text = @"Flux";
    label.font = [UIFont systemFontOfSize:20 weight:UIFontWeightSemibold];
    label.translatesAutoresizingMaskIntoConstraints = NO;
    [self.view addSubview:label];
    [NSLayoutConstraint activateConstraints:@[
        [label.centerXAnchor constraintEqualToAnchor:self.view.centerXAnchor],
        [label.centerYAnchor constraintEqualToAnchor:self.view.centerYAnchor],
    ]];
    [self extractAndOpen];
}
- (void)extractAndOpen {
    NSMutableArray *texts = [NSMutableArray array];
    dispatch_group_t group = dispatch_group_create();
    for (NSExtensionItem *item in self.extensionContext.inputItems) {
        if (item.attributedContentText.string.length)
            [texts addObject:item.attributedContentText.string];
        for (NSItemProvider *provider in item.attachments) {
            for (NSString *type in @[UTTypeURL.identifier,
                                     UTTypePlainText.identifier]) {
                if (![provider hasItemConformingToTypeIdentifier:type])
                    continue;
                dispatch_group_enter(group);
                [provider loadItemForTypeIdentifier:type options:nil
                    completionHandler:^(id data, NSError *error) {
                        @synchronized (texts) {
                            if ([data isKindOfClass:[NSURL class]])
                                [texts addObject:[data absoluteString]];
                            else if ([data isKindOfClass:[NSString class]])
                                [texts addObject:data];
                        }
                        dispatch_group_leave(group);
                    }];
                break;
            }
        }
    }
    dispatch_group_notify(group, dispatch_get_main_queue(), ^{
        NSString *text = [texts componentsJoinedByString:@" "];
        if (!text.length) { [self finish]; return; }
        NSString *encoded = [text
            stringByAddingPercentEncodingWithAllowedCharacters:
                [NSCharacterSet URLQueryAllowedCharacterSet]];
        NSURL *url = [NSURL URLWithString:
            [NSString stringWithFormat:@"flux://resolve?text=%@", encoded]];
        [self openUrl:url];
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW,
                                     (int64_t)(0.4 * NSEC_PER_SEC)),
                       dispatch_get_main_queue(), ^{ [self finish]; });
    });
}
- (void)openUrl:(NSURL *)url {
    UIResponder *responder = self;
    while (responder) {
        if ([responder respondsToSelector:
                @selector(openURL:options:completionHandler:)]) {
            [responder performSelector:
                @selector(openURL:options:completionHandler:)
                            withObject:url withObject:@{}];
            return;
        }
        responder = responder.nextResponder;
    }
    [self.extensionContext openURL:url completionHandler:nil];
}
- (void)finish {
    [self.extensionContext completeRequestReturningItems:@[]
                                        completionHandler:nil];
}
@end
