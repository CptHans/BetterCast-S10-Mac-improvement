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

static void setDisplayP3ColorSpace(CGDirectDisplayID displayID) {
    void *skyLight = dlopen("/System/Library/PrivateFrameworks/SkyLight.framework/SkyLight", RTLD_LAZY | RTLD_LOCAL);
    if (!skyLight) return;
    SLSSetDisplayColorSpaceFunction setColorSpace = dlsym(skyLight, "SLSSetDisplayColorSpace");
    CGColorSpaceRef colorSpace = CGColorSpaceCreateWithName(kCGColorSpaceDisplayP3);
    if (setColorSpace && colorSpace) setColorSpace(displayID, colorSpace);
    if (colorSpace) CFRelease(colorSpace);
    dlclose(skyLight);
}

id createVirtualDisplay(int width, int height, int ppi, BOOL hiDPI, int refreshRate, NSString *name, unsigned int serialNum, BOOL wideColorGamut, BOOL hdrEnabled) {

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
    descriptor.maxPixelsHigh = height;
    descriptor.maxPixelsWide = width;
    descriptor.sizeInMillimeters = CGSizeMake(25.4 * width / ppi, 25.4 * height / ppi);
    descriptor.serialNum = serialNum;
    descriptor.productID = serialNum;
    descriptor.vendorID = 1;

    CGVirtualDisplay *display = [[CGVirtualDisplay alloc] initWithDescriptor:descriptor];

    int modeWidth = hiDPI ? width / 2 : width;
    int modeHeight = hiDPI ? height / 2 : height;
    CGVirtualDisplayMode *mode = hdrEnabled
        ? [[CGVirtualDisplayMode alloc] initWithWidth:modeWidth height:modeHeight refreshRate:(refreshRate > 0 ? refreshRate : 60) transferFunction:1]
        : [[CGVirtualDisplayMode alloc] initWithWidth:modeWidth height:modeHeight refreshRate:(refreshRate > 0 ? refreshRate : 60)];
    settings.modes = @[mode];

    if (![display applySettings:settings])
        return nil;

    if (wideColorGamut || hdrEnabled) setDisplayP3ColorSpace(display.displayID);
    return display;
}
