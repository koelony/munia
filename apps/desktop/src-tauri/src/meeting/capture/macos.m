// ScreenCaptureKit needs a display filter even for an audio-only output.
// Never register a screen output or request a microphone from this stream.
#import <ScreenCaptureKit/ScreenCaptureKit.h>
#import <CoreGraphics/CoreGraphics.h>

// Check the same ScreenCaptureKit authorization used at start. On newer
// macOS versions the CoreGraphics check alone may miss session approval.
// No stream is started and no display/window metadata is retained.
int munia_meeting_permission(bool request) {
    @autoreleasepool {
        if (@available(macOS 13.0, *)) {
            if (!request) return CGPreflightScreenCaptureAccess() ? 0 : 2;
            dispatch_semaphore_t done = dispatch_semaphore_create(0);
            __block BOOL allowed = NO;
            [SCShareableContent getShareableContentExcludingDesktopWindows:YES
                onScreenWindowsOnly:YES completionHandler:^(SCShareableContent *content, NSError *error) {
                    allowed = !error && content.displays.count > 0;
                    dispatch_semaphore_signal(done);
                }];
            if (dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 60 * NSEC_PER_SEC)))
                return 2;
            return allowed && CGPreflightScreenCaptureAccess() ? 0 : 2;
        }
        return 1;
    }
}

typedef void (*Receive)(const void *, const float *, size_t, uint64_t);

API_AVAILABLE(macos(13.0))
@interface MuniaMeetingOutput : NSObject <SCStreamOutput, SCStreamDelegate>
@property(nonatomic) const void *context;
@property(nonatomic) Receive receive;
@property(nonatomic, strong) SCStream *stream;
- (void)detach;
@end

@implementation MuniaMeetingOutput
- (void)detach {
    // No native callbacks may borrow the Rust allocation after this returns.
    @synchronized (self) {
        self.context = NULL;
    }
    SCStream *stream = self.stream;
    self.stream = nil;
    [stream stopCaptureWithCompletionHandler:nil];
}

- (void)stream:(SCStream *)stream didStopWithError:(NSError *)error {
    @synchronized (self) {
        if (self.context) self.receive(self.context, NULL, 0, 0);
    }
}

- (void)stream:(SCStream *)stream didOutputSampleBuffer:(CMSampleBufferRef)sample
        ofType:(SCStreamOutputType)type {
    if (type != SCStreamOutputTypeAudio) return;
    CMItemCount count = CMSampleBufferGetNumSamples(sample);
    if (count == 0) return; // e.g. an end-of-stream marker
    CMFormatDescriptionRef description = CMSampleBufferGetFormatDescription(sample);
    const AudioStreamBasicDescription *format = description ?
        CMAudioFormatDescriptionGetStreamBasicDescription(description) : NULL;
    AudioBufferList list = {0};
    CMBlockBufferRef block = NULL;
    const float *data = NULL;
    if (CMSampleBufferIsValid(sample) && CMSampleBufferDataIsReady(sample) &&
        count > 0 && count <= 16000 && format && format->mFormatID == kAudioFormatLinearPCM &&
        (format->mFormatFlags & kAudioFormatFlagIsFloat) && format->mBitsPerChannel == 32 &&
        format->mChannelsPerFrame == 1 && format->mSampleRate == 16000 &&
        format->mBytesPerFrame == sizeof(float) &&
        CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(sample, NULL, &list,
            sizeof(list), NULL, NULL, kCMSampleBufferFlag_AudioBufferList_Assure16ByteAlignment,
            &block) == noErr && list.mNumberBuffers == 1 &&
        list.mBuffers[0].mDataByteSize == count * sizeof(float)) {
        data = list.mBuffers[0].mData;
    }

    // The presentation time is the first frame in host-clock time. Bound
    // the fallback for devices that deliver a different clock or invalid PTS.
    CMTime now = CMClockGetTime(CMClockGetHostTimeClock());
    double age = CMTimeGetSeconds(CMTimeSubtract(now, CMSampleBufferGetPresentationTimeStamp(sample)));
    if (!(age >= 0 && age < 10)) age = data ? (double)count / 16000 : 0;
    @synchronized (self) {
        if (self.context) self.receive(self.context, data, data ? count : 0, age * NSEC_PER_SEC);
    }
    if (block) CFRelease(block);
}
@end

// Runs on the meeting thread. Completion blocks only capture heap-owned
// objects, so even a delayed permission prompt cannot outlive stack storage.
int munia_meeting_start(const void *context, Receive receive, void **handle) {
    @autoreleasepool {
        if (@available(macOS 13.0, *)) {
            dispatch_semaphore_t ready = dispatch_semaphore_create(0);
            __block SCDisplay *display = nil;
            __block BOOL denied = NO;
            [SCShareableContent getShareableContentExcludingDesktopWindows:YES
                onScreenWindowsOnly:YES completionHandler:^(SCShareableContent *content, NSError *error) {
                    denied = error.code == SCStreamErrorUserDeclined;
                    display = content.displays.firstObject;
                    dispatch_semaphore_signal(ready);
                }];
            if (dispatch_semaphore_wait(ready, dispatch_time(DISPATCH_TIME_NOW, 15 * NSEC_PER_SEC)))
                return 2;
            if (!display) return denied ? 2 : 3;

            SCContentFilter *filter = [[SCContentFilter alloc] initWithDisplay:display excludingWindows:@[]];
            SCStreamConfiguration *config = [SCStreamConfiguration new];
            config.width = 2;
            config.height = 2;
            config.minimumFrameInterval = CMTimeMake(1, 1);
            config.capturesAudio = YES;
            config.excludesCurrentProcessAudio = YES;
            config.sampleRate = 16000;
            config.channelCount = 1;

            MuniaMeetingOutput *output = [MuniaMeetingOutput new];
            output.context = context;
            output.receive = receive;
            SCStream *stream = [[SCStream alloc] initWithFilter:filter configuration:config delegate:output];
            dispatch_queue_t queue = dispatch_queue_create("munia.meeting.audio", DISPATCH_QUEUE_SERIAL);
            if (![stream addStreamOutput:output type:SCStreamOutputTypeAudio sampleHandlerQueue:queue error:nil]) {
                [output detach];
                return 3;
            }
            output.stream = stream;
            __block int status = 3;
            [stream startCaptureWithCompletionHandler:^(NSError *error) {
                @synchronized (output) {
                    if (output.context) {
                        status = !error ? 0 : (error.code == SCStreamErrorUserDeclined ? 2 : 3);
                    } else if (!error) {
                        // A start completed after the timeout and detach.
                        [stream stopCaptureWithCompletionHandler:nil];
                    }
                }
                dispatch_semaphore_signal(ready);
            }];
            if (dispatch_semaphore_wait(ready, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC))) {
                [output detach];
                return 3;
            }
            if (status) {
                [output detach];
                return status;
            }
            *handle = (__bridge_retained void *)output;
            return 0;
        }
        return 1;
    }
}

void munia_meeting_stop(void *handle) {
    @autoreleasepool {
        if (@available(macOS 13.0, *)) {
            MuniaMeetingOutput *output = (__bridge_transfer MuniaMeetingOutput *)handle;
            [output detach];
        }
    }
}
