// -*- Mode: ObjC; tab-width: 4; indent-tabs-mode: nil; c-basic-offset: 4; fill-column: 100 -*-

// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

#import <CoreGraphics/CoreGraphics.h>
#import <Foundation/Foundation.h>
#import <dlfcn.h>

#import "CGVirtualDisplay.h"
#import "CGVirtualDisplayDescriptor.h"
#import "CGVirtualDisplayMode.h"
#import "CGVirtualDisplaySettings.h"

#import "VirtualDisplay.h"

typedef CGError (*SLSSetDisplayColorSpaceFunction)(CGDirectDisplayID, CGColorSpaceRef);

/// The public CGVirtualDisplay API only lands the display in the default (sRGB) colour
/// space; wide-colour/HDR capture needs the display itself to be in Display P3 so the
/// compositor hands us wide-gamut surfaces. SkyLight is private, so look the symbol up
/// at runtime and keep the display usable if it is ever missing.
static void setDisplayP3ColorSpace(CGDirectDisplayID displayID) {
    void *skyLight = dlopen("/System/Library/PrivateFrameworks/SkyLight.framework/SkyLight", RTLD_LAZY | RTLD_LOCAL);
    if (!skyLight) return;
    SLSSetDisplayColorSpaceFunction setColorSpace = dlsym(skyLight, "SLSSetDisplayColorSpace");
    CGColorSpaceRef colorSpace = CGColorSpaceCreateWithName(kCGColorSpaceDisplayP3);
    if (setColorSpace && colorSpace) setColorSpace(displayID, colorSpace);
    if (colorSpace) CFRelease(colorSpace);
    dlclose(skyLight);
}

id createVirtualDisplay(int width, int height, int ppi, BOOL hiDPI, NSString *name, unsigned int serialNum, int refreshRate, NSArray<NSValue *> *pointModes, BOOL wideColorGamut, BOOL hdrEnabled) {

    CGVirtualDisplaySettings *settings = [[CGVirtualDisplaySettings alloc] init];
    settings.hiDPI = hiDPI;

    CGVirtualDisplayDescriptor *descriptor = [[CGVirtualDisplayDescriptor alloc] init];
    descriptor.queue = dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_HIGH, 0);
    descriptor.name = name;

    // See System Preferences > Displays > Color > Open Profile > Apple display native information
    descriptor.whitePoint = CGPointMake(0.3125, 0.3291);
    descriptor.bluePrimary = CGPointMake(0.1494, 0.0557);
    descriptor.greenPrimary = CGPointMake(0.2559, 0.6983);
    descriptor.redPrimary = CGPointMake(0.6797, 0.3203);
    // Each point is 2x2 pixels in a HiDPI mode, so the framebuffer has to fit the
    // largest listed mode at that density as well as the nominal size.
    unsigned int density = hiDPI ? 2 : 1;
    unsigned int framebufferWide = width, framebufferHigh = height;
    for (NSValue *value in pointModes) {
        NSSize size = value.sizeValue;
        framebufferWide = MAX(framebufferWide, (unsigned int)size.width * density);
        framebufferHigh = MAX(framebufferHigh, (unsigned int)size.height * density);
    }
    descriptor.maxPixelsHigh = framebufferHigh;
    descriptor.maxPixelsWide = framebufferWide;
    descriptor.sizeInMillimeters = CGSizeMake(25.4 * width / ppi, 25.4 * height / ppi);
    descriptor.serialNum = serialNum;
    descriptor.productID = serialNum;
    descriptor.vendorID = 1;

    CGVirtualDisplay *display = [[CGVirtualDisplay alloc] initWithDescriptor:descriptor];

    double hz = refreshRate > 0 ? refreshRate : 60;
    NSMutableArray<NSValue *> *modeSizes = [NSMutableArray arrayWithArray:pointModes];
    if (modeSizes.count == 0) {
        unsigned int modeWide = width, modeHigh = height;
        if (settings.hiDPI) {
            modeWide /= 2;
            modeHigh /= 2;
        }
        [modeSizes addObject:[NSValue valueWithSize:NSMakeSize(modeWide, modeHigh)]];
    }

    // The private transfer-function argument is how a mode advertises HDR; 1 is the PQ
    // (SMPTE ST 2084) curve that our HEVC Main10 stream carries.
    NSMutableArray<CGVirtualDisplayMode *> *modes = [NSMutableArray array];
    for (NSValue *value in modeSizes) {
        NSSize size = value.sizeValue;
        CGVirtualDisplayMode *mode = hdrEnabled
            ? [[CGVirtualDisplayMode alloc] initWithWidth:(unsigned int)size.width
                                                   height:(unsigned int)size.height
                                              refreshRate:hz
                                         transferFunction:1]
            : [[CGVirtualDisplayMode alloc] initWithWidth:(unsigned int)size.width
                                                   height:(unsigned int)size.height
                                              refreshRate:hz];
        [modes addObject:mode];
    }
    settings.modes = modes;

    if (![display applySettings:settings])
        return nil;

    if (wideColorGamut || hdrEnabled) setDisplayP3ColorSpace(display.displayID);
    return display;
}
