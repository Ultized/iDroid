// SPDX-License-Identifier: GPL-3.0-or-later
// Loaded into SpringBoard on the Duo only. Android has already decided which
// display the user can see and how it is held. Deliver both decisions together
// to the two built-in scenes, keeping the workspace (and its apps) alive.
#import <objc/message.h>
#import <objc/runtime.h>
#include <dispatch/dispatch.h>
#include <fcntl.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>

#define SEND(type, ...) ((type (*)(id, SEL, ##__VA_ARGS__))objc_msgSend)
static BOOL responds(id obj, SEL op) {
  return obj && class_respondsToSelector(object_getClass(obj), op);
}
static id ask(id obj, const char *name) {
  SEL op = sel_registerName(name);
  return responds(obj, op) ? SEND(id)(obj, op) : nil;
}

static int panelFd;
static dispatch_source_t changes;
static uint32_t wanted, applied;
static unsigned retries;
static BOOL retryPending;
static id primary;
// The panels may have different natural orientations. Waking the destination
// must not also relayout the workspace on the departing scene.
static id managers[3];
static long orientations[3];
static id (*originalInputs)(id, SEL, long);
static void (*originalUpdate)(id, SEL, BOOL, id);
static long (*originalStyle)(id, SEL, id);
static BOOL selecting, transferring;

// Without two physical accelerometers the pose provider reports unknown again
// on each wake. Supply just the device orientation. The normal traits pipeline
// still arbitrates app support and rotation lock.
static id orientationInputs(id self, SEL cmd, long value) {
  for (unsigned i = 1; i <= 2; ++i)
    if (managers[i] == self) return originalInputs(self, cmd, orientations[i]);
  return originalInputs(self, cmd, value);
}

// The destination can defer orientation changes until it becomes primary.
// Android has already animated this change, even when the deferred update
// arrives with its own animation request.
static void updateOrientation(id self, SEL cmd, BOOL animated, id reason) {
  originalUpdate(self, cmd, transferring ? NO : animated, reason);
}

static void installInputs(id manager) {
  if (originalInputs) return;
  SEL op = sel_registerName("_orientationInputsForDeviceOrientation:");
  Method method = class_getInstanceMethod(object_getClass(manager), op);
  if (!method || strcmp(method_getTypeEncoding(method), "@24@0:8q16")) return;
  originalInputs = (id (*)(id, SEL, long))method_setImplementation(method, (IMP)orientationInputs);
  op = sel_registerName("_updateDeviceOrientationAnimated:forReason:");
  method = class_getInstanceMethod(object_getClass(manager), op);
  if (method && !strcmp(method_getTypeEncoding(method), "v28@0:8B16@20"))
    originalUpdate = (void (*)(id, SEL, BOOL, id))method_setImplementation(method, (IMP)updateOrientation);
}

// The host sends a discrete change of display. The default interactive
// transition hides the destination while waiting for continuous hinge data
// which is not part of that change. Leave other scene transitions alone.
static long transitionStyle(id self, SEL cmd, id resolver) {
  return selecting ? 0 : originalStyle(self, cmd, resolver);
}

static void installStyle(id coordinator) {
  if (originalStyle) return;
  SEL op = sel_registerName("preferredTransitionStyleForDisplayContentModeResolver:");
  Method method = class_getInstanceMethod(object_getClass(coordinator), op);
  if (!method || strcmp(method_getTypeEncoding(method), "q24@0:8@16")) return;
  originalStyle = (long (*)(id, SEL, id))method_setImplementation(method, (IMP)transitionStyle);
}

struct Bounds { double x, y, width, height; };
static id panelScene(id app, unsigned surface) {
  id scenes = ask(ask(app, "connectedScenes"), "allObjects");
  unsigned long count = SEND(unsigned long)(scenes, sel_registerName("count"));
  SEL bounds = sel_registerName("nativeBounds");
  for (unsigned long i = 0; i < count; ++i) {
    id scene = SEND(id, unsigned long)(scenes, sel_registerName("objectAtIndex:"), i);
    if (!responds(scene, sel_registerName("traitsPipelineManager"))) continue;
    id screen = ask(scene, "screen");
    if (!responds(screen, bounds)) continue;
    // surfaceType describes the layout policy (both support resizing). The
    // short edge of the scanout identifies the physical screen in either orientation.
    struct Bounds b = SEND(struct Bounds)(screen, bounds);
    double edge = b.width < b.height ? b.width : b.height;
    if (surface == 1 ? edge == 1398 : (edge == 1878 || edge == 2007)) return scene;
  }
  return nil;
}

static unsigned checks;
static void presentScene(void *context) {
  uint32_t token = (uint32_t)(uintptr_t)context;
  if (token != (wanted & ~12u)) return;
  id app = ask((id)objc_getClass("UIApplication"), "sharedApplication");
  id coordinator = ask(app, "displayContentModeCoordinator");
  id scene = panelScene(app, token & 3);
  if (!scene || ask(coordinator, "primaryWindowScene") != scene) {
    // A reversed fold can have a gap between transition contexts. Don't
    // strand the display until the kernel timeout if primary is still moving.
    if (checks) {
      --checks;
      dispatch_after_f(dispatch_time(DISPATCH_TIME_NOW, 16 * NSEC_PER_MSEC), dispatch_get_main_queue(),
                       context, presentScene);
    } else {
      transferring = NO;
    }
    return;
  }
  transferring = NO;
  if (write(panelFd, &token, sizeof token) != sizeof token) return;
  // The compositor can go idle at the end of a transfer. Ask for a fresh
  // commit after opening the new scanout, even on a completely static page.
  id windows = ask(scene, "windows");
  unsigned long count = SEND(unsigned long)(windows, sel_registerName("count"));
  for (unsigned long i = 0; i < count; ++i) {
    id window = SEND(id, unsigned long)(windows, sel_registerName("objectAtIndex:"), i);
    SEL redraw = sel_registerName("setNeedsDisplay");
    if (responds(window, redraw)) SEND(void)(window, redraw);
  }
}

static void sceneReady(void *context) {
  // Match the panel and generation. A turn before the first frame advances
  // the generation too, so a callback for the previous orientation is stale.
  if ((uint32_t)(uintptr_t)context != (wanted & ~12u)) return;
  id app = ask((id)objc_getClass("UIApplication"), "sharedApplication");
  id coordinator = ask(app, "displayContentModeCoordinator");
  if (ask(coordinator, "currentTransitionContext") && checks) {
    --checks;
    dispatch_after_f(dispatch_time(DISPATCH_TIME_NOW, 16 * NSEC_PER_MSEC), dispatch_get_main_queue(),
                     context, sceneReady);
    return;
  }
  // Drain the final transaction, including orientation deferred by the swap.
  id transaction = (id)objc_getClass("CATransaction");
  SEL flush = sel_registerName("flush");
  if (responds(transaction, flush)) SEND(void)(transaction, flush);
  dispatch_after_f(dispatch_time(DISPATCH_TIME_NOW, 32 * NSEC_PER_MSEC), dispatch_get_main_queue(),
                   context, presentScene);
}

static BOOL apply(void) {
  id app = ask((id)objc_getClass("UIApplication"), "sharedApplication");
  id coordinator = ask(app, "displayContentModeCoordinator");
  SEL acquire = sel_registerName("acquireForcePrimaryContentAssertionForWindowScene:reason:invalidationHandler:");
  if (!responds(coordinator, acquire)) return NO;
  id scene = panelScene(app, wanted & 3);
  id manager = ask(scene, "traitsPipelineManager");
  if (!manager) return NO;
  static const long directions[] = {1, 3, 2, 4};  // UIDeviceOrientation in CCW order
  managers[wanted & 3] = manager;
  orientations[wanted & 3] = directions[(wanted >> 2) & 3];
  installInputs(manager);
  id reason = SEND(id, const char *)((id)objc_getClass("NSString"), sel_registerName("stringWithUTF8String:"),
                                    "Host display change");
  BOOL switching = (applied & 3) != (wanted & 3);
  BOOL handoff = (applied >> 4) != (wanted >> 4);
  if (handoff) transferring = YES;
  SEL update = sel_registerName("_updateDeviceOrientationAnimated:forReason:");
  // Lay out the destination before moving the foreground application. Otherwise
  // its last orientation can briefly be applied again as it becomes primary.
  if (originalInputs && responds(manager, update))
    SEND(void, BOOL, id)(manager, update, NO, reason);
  if (switching) {
    // Keep a primary scene throughout the handoff, even on a fast fold/unfold.
    installStyle(coordinator);
    selecting = YES;
    id next = SEND(id, id, id, id)(coordinator, acquire, scene, reason, nil);
    selecting = NO;
    if (!next) { transferring = NO; return NO; }
    next = SEND(id)(next, sel_registerName("retain"));
    SEND(void)(primary, sel_registerName("invalidate"));
    SEND(void)(primary, sel_registerName("release"));
    primary = next;
  }
  applied = wanted;
  if (handoff) {
    checks = 200;
    dispatch_after_f(dispatch_time(DISPATCH_TIME_NOW, 16 * NSEC_PER_MSEC), dispatch_get_main_queue(),
                     (void *)(uintptr_t)(applied & ~12u), sceneReady);
  }
  return YES;
}

// The channel can become readable before the scenes have connected at boot.
// One bounded retry chain always picks up the newest state.
static void syncPanel(void *unused) {
  retryPending = NO;
  if (applied == wanted || apply() || !retries) return;
  --retries;
  retryPending = YES;
  dispatch_after_f(dispatch_time(DISPATCH_TIME_NOW, 100 * NSEC_PER_MSEC), dispatch_get_main_queue(), NULL, syncPanel);
}

static void changed(void *unused) {
  uint32_t pose;
  if (read(panelFd, &pose, sizeof pose) != sizeof pose || (pose & 3) == 0 || (pose & 3) == 3) return;
  wanted = pose;
  retries = 300;
  if (!retryPending) syncPanel(NULL);
}

__attribute__((constructor)) static void startPanel(void) {
  panelFd = open("/dev/idroid-duo-panel", O_RDWR | O_NONBLOCK);
  if (panelFd < 0) return;
  changes = dispatch_source_create(DISPATCH_SOURCE_TYPE_READ, panelFd, 0, dispatch_get_main_queue());
  if (!changes) { close(panelFd); return; }
  dispatch_source_set_event_handler_f(changes, changed);
  dispatch_resume(changes);
}
