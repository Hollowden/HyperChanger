// SPDX-License-Identifier: AGPL-3.0-or-later
// Folder backdrop animation adapted from upstream 9a4d5a5 for 8.01.03.308.
// Allocations and call sites belong to this build of libapp.so.
.text

.macro leaf name
    .p2align 2
    .hidden folder_background_\name
    .global folder_background_\name
    .type folder_background_\name, %function
folder_background_\name:
    hint #38
.endm

.macro dereference reg, base, offset, fallback
    ldur w\reg, [x\base, #\offset]
    add x\reg, x\reg, x28, lsl #32
    tbz w\reg, #0, \fallback
    cmp w\reg, w22
    b.eq \fallback
    cmp w\reg, w8
    b.eq \fallback
.endm

.macro header offset, low, high
    movz w2, #\low
    movk w2, #\high, lsl #16
    str x2, [x1, #\offset]
.endm

.equ marker, 0x7a

// Add a noninteractive backdrop before the stock edge and grid. Stack layout,
// scrolling, hit testing, and the original viewport key stay in stock code.
leaf children
    stur w0, [x1, #0xb] // Stock list length, Smi(2).
    adrp x4, folder_background_enabled
    add x4, x4, :lo12:folder_background_enabled
    ldar w4, [x4]
    cbz w4, .Lchildren_resume

    ldr x8, [x27, #0x40] // Dart late-initialization sentinel.
    ldr x9, [x26, #0x78]
    ldr x9, [x9, #0x3928] // FolderClingGetxController.
    tbz w9, #0, .Lchildren_resume
    cmp w9, w22
    b.eq .Lchildren_resume
    cmp w9, w8
    b.eq .Lchildren_resume
    dereference 10, 9, 0x43, .Lchildren_resume // FolderAnimController.
    dereference 13, 10, 0x8b, .Lchildren_resume // Stock icon-opacity Value.
    mov w11, w22
    dereference 12, 10, 0x77, .Lfind_closure
    dereference 11, 12, 0x47, .Lno_progress
    mov w13, w11
    b .Lfind_closure
.Lno_progress:
    mov w11, w22
.Lfind_closure:
    // Use the stock AnimFolderIconBgWidget Folme builder callback.
    add x7, x27, #0x93, lsl #12
    ldr x7, [x7, #0xe40]
    tbz w7, #0, .Lchildren_resume
    ldur x10, [x7, #7]
    sub x6, x17, #5, lsl #12
    sub x6, x6, #0xc64 // 0x1573e94 - 0x156e230.
    cmp x10, x6
    b.ne .Lchildren_resume

    .equ fill, 0
    .equ stroke, 48
    .equ radius, 96
    .equ corners, 128
    .equ side, 160
    .equ shape, 192
    .equ decoration, 208
    .equ widget, 240
    .equ context, 272
    .equ closure, 304
    .equ builder, 352
    .equ ignore_pointer, 384
    .equ horizontal_inset, 416
    .equ bottom_inset, 432
    .equ positioned, 448
    .equ array, 496
    .equ list, 528
    .equ allocation_size, 560

    // Reserve a contiguous young-space block with no safepoint or mutation
    // of a pre-existing object's references.
    mov x14, x1
    ldp x1, x2, [x26, #0x60]
    adds x3, x1, #allocation_size
    b.cs .Lchildren_restore
    cmp x2, x3
    b.ls .Lchildren_restore

    // Color stores four doubles in a/r/g/b order and an sRGB reference.
    add x4, x27, #0xc, lsl #12
    ldr w4, [x4, #0xf88]
    adr x5, .Lcolors
    // BlurUtilities caches the system setting here. Its observer updates this
    // slot on material_style changes. The value 1 is the Dart Smi 2.
    ldr x6, [x26, #0x78]
    ldr w6, [x6, #0x2628]
    cmp w6, #2
    b.eq .Lpalette_ready
    adr x5, .Lfrost_colors
.Lpalette_ready:
    header fill, 0xd31c, 0x253
    ldp x6, x7, [x5]
    stp x6, x7, [x1, #fill + 8]
    ldp x6, x7, [x5, #16]
    stp x6, x7, [x1, #fill + 24]
    stp w4, wzr, [x1, #fill + 40]
    header stroke, 0xd31c, 0x253
    ldp x6, x7, [x5, #32]
    stp x6, x7, [x1, #stroke + 8]
    ldp x6, x7, [x5, #48]
    stp x6, x7, [x1, #stroke + 24]
    stp w4, wzr, [x1, #stroke + 40]

    header radius, 0xc21c, 0x254
    adrp x4, folder_background_radius
    add x4, x4, :lo12:folder_background_radius
    ldar w4, [x4]
    // Convert -64..96 to 0..80 logical pixels with 32 at the default 0.
    add w4, w4, #64
    scvtf d0, w4
    fmov d1, #0.5
    fmul d0, d0, d1
    fmov x4, d0
    stp x4, x4, [x1, #radius + 8]
    str xzr, [x1, #radius + 24]
    header corners, 0x821c, 0x16e
    add w4, w1, #radius + 1
    stp w4, w4, [x1, #corners + 8]
    stp w4, w4, [x1, #corners + 16]
    str xzr, [x1, #corners + 24]

    header side, 0x521c, 0x1a3
    add w4, w1, #stroke + 1
    str w4, [x1, #side + 8]
    ldp x6, x7, [x5, #64] // Width and inward stroke alignment.
    stur x6, [x1, #side + 12]
    add x4, x27, #0x4f, lsl #12
    ldr w4, [x4, #0x200]
    str w4, [x1, #side + 20]
    str x7, [x1, #side + 24]
    // RoundedSuperellipseBorder(side, borderRadius).
    header shape, 0x711c, 0x175
    add w4, w1, #side + 1
    add w5, w1, #corners + 1
    stp w4, w5, [x1, #shape + 8]

    // ShapeDecoration(color, gradient, image, shadows, shape).
    header decoration, 0x221c, 0x1b0
    add w4, w1, #fill + 1
    stp w4, w22, [x1, #decoration + 8]
    stp w22, w22, [x1, #decoration + 16]
    add w4, w1, #shape + 1
    stp w4, w22, [x1, #decoration + 24]

    header widget, 0x921c, 0x1f4
    add x6, x1, #widget
    stp w22, w22, [x6, #8] // Key and unused child.
    add w4, w1, #decoration + 1
    add x5, x27, #0x77, lsl #12
    ldr w5, [x5, #0x700] // DecorationPosition.background.
    stp w4, w5, [x6, #16]
    stp w22, w22, [x6, #24]

    header context, 0xd21c, 0x1
    add x12, x1, #context
    mov w4, #3
    mov w5, #marker
    stp w4, w22, [x12, #8]
    stp w5, w9, [x12, #16]
    stp w11, w22, [x12, #24]

    // Re-read the Function; palette and stroke allocation used x7 as scratch.
    add x7, x27, #0x93, lsl #12
    ldr x7, [x7, #0xe40]
    ldur x6, [x7, #7]
    header closure, 0x935c, 0x3
    add x12, x1, #closure
    stp w22, w22, [x12, #8]
    stp w22, w7, [x12, #16]
    add w4, w1, #context + 1
    stp w4, w22, [x12, #24]
    stp x6, xzr, [x12, #32]

    header builder, 0x021c, 0x23a
    add x12, x1, #builder
    stp w22, w13, [x12, #8]
    add w4, w1, #closure + 1
    add w5, w1, #widget + 1
    stp w4, w5, [x12, #16]
    stp w22, w22, [x12, #24]

    header ignore_pointer, 0x321c, 0x1f5
    add x12, x1, #ignore_pointer
    add w4, w1, #builder + 1
    stp w22, w4, [x12, #8]
    add w4, w22, #0x20 // true
    stp w4, w22, [x12, #16]
    stp w22, w22, [x12, #24]

    header horizontal_inset, 0xe15c, 0x3
    fmov d0, #-8.0
    str d0, [x1, #horizontal_inset + 8]
    header bottom_inset, 0xe15c, 0x3
    fmov d0, #-14.0
    str d0, [x1, #bottom_inset + 8]
    header positioned, 0xf31c, 0x1f8
    add x12, x1, #positioned
    add w4, w1, #ignore_pointer + 1
    stp w22, w4, [x12, #8]
    add x4, x27, #0x29, lsl #12
    ldr w4, [x4, #0x350] // Same parent-data type as the stock grid edge.
    add w5, w1, #horizontal_inset + 1
    stp w4, w5, [x12, #16]
    ldr w4, [x27, #0x18f8] // Boxed 0.0.
    stp w4, w5, [x12, #24]
    add w4, w1, #bottom_inset + 1
    stp w4, w22, [x12, #32]
    stp w22, w22, [x12, #40]

    header array, 0xa21c, 0x5
    add x12, x1, #array
    ldur w4, [x14, #0xf]
    add x4, x4, x28, lsl #32
    ldur w5, [x4, #7]
    mov w7, #6 // Smi(3).
    stp w5, w7, [x12, #8]
    add w5, w1, #positioned + 1
    ldur w6, [x4, #0xf]
    stp w5, w6, [x12, #16]
    ldur w6, [x4, #0x13]
    stp w6, w22, [x12, #24]
    header list, 0xc21c, 0x5
    add x12, x1, #list
    ldur w5, [x14, #7]
    stp w5, w7, [x12, #8]
    add w5, w1, #array + 1
    stp w5, w22, [x12, #16]
    stp w22, w22, [x12, #24]
    str x3, [x26, #0x60]
    add x6, x1, #list + 1
    stur x6, [x29, #-8] // Stack's existing children local.
.Lchildren_restore:
    mov x1, x14
.Lchildren_resume:
    br x17
.size folder_background_children, .-folder_background_children

.macro panel_context fallback
    ldr x9, [x29, #0x20]
    ldur w9, [x9, #0x17]
    add x9, x9, x28, lsl #32
    ldur w10, [x9, #0xf]
    cmp w10, #marker
    b.ne \fallback
.endm

// Switch only our callback from collapsed icon opacity to Folme progress.
leaf progress
    ldur w0, [x1, #0x8b]
    panel_context .Lprogress_resume
    ldur w10, [x9, #0x17]
    cmp w10, w22
    csel w0, w0, w10, eq
.Lprogress_resume:
    br x17
.size folder_background_progress, .-folder_background_progress

leaf transform
    ldur d0, [x1, #7]
    panel_context .Ltransform_resume
    fmov d1, #1.0
    ldur w10, [x9, #0x17]
    cmp w10, w22
    b.ne .Lhave_fraction
    fsub d0, d1, d0
.Lhave_fraction:
    adrp x10, folder_background_enabled
    add x10, x10, :lo12:folder_background_enabled
    ldar w10, [x10]
    cbz w10, .Lhide
    fcmp d0, d0
    b.vs .Lhide
    fmov d2, xzr
    fmax d0, d0, d2
    fmin d0, d0, d1
    fcmp d0, #0.0
    b.le .Ltransform_resume

    // Convert both measured rects into the expanded grid's local space.
    // The icon rect already includes its own scale from initProgressListener.
    // gridViewWidth and gridViewHeight use the folder's separate Rx scale.
    ldr x8, [x27, #0x40]
    dereference 9, 9, 0x13, .Ltransform_resume
    dereference 10, 9, 0xaf, .Ltransform_resume
    dereference 10, 10, 0x13, .Ltransform_resume
    ldur w11, [x10, #-1]
    ubfx w11, w11, #12, #20
    cmp w11, #0x3e // The Rx scale is a boxed double.
    b.ne .Ltransform_resume
    ldur d24, [x10, #7]
    fcmp d24, #0.0
    b.ls .Ltransform_resume
    fmov d2, #16.0
    fcmp d24, d2
    b.hi .Ltransform_resume
    dereference 9, 9, 0x43, .Ltransform_resume
    dereference 9, 9, 0x77, .Ltransform_resume
    dereference 10, 9, 0x43, .Ltransform_resume // Collapsed folder icon rect.
    dereference 11, 9, 0x3f, .Ltransform_resume // Expanded grid rect.
    ldur d16, [x10, #7]
    ldur d17, [x10, #0xf]
    ldur d18, [x10, #0x17]
    ldur d19, [x10, #0x1f]
    ldur d20, [x11, #7]
    ldur d21, [x11, #0xf]
    ldur d22, [x11, #0x17]
    ldur d23, [x11, #0x1f]
    fsub d18, d18, d16
    fsub d19, d19, d17
    fsub d22, d22, d20
    fsub d23, d23, d21
    fdiv d18, d18, d24
    fdiv d19, d19, d24
    fdiv d22, d22, d24
    fdiv d23, d23, d24
    fmov d2, #16.0 // 8 logical pixels of outset on each side.
    fadd d22, d22, d2
    fmov d2, #14.0
    fadd d23, d23, d2
    fcmp d18, #0.0
    b.le .Ltransform_resume
    fcmp d19, #0.0
    b.le .Ltransform_resume
    fcmp d22, #0.0
    b.le .Ltransform_resume
    fcmp d23, #0.0
    b.le .Ltransform_resume

    // Interpolate X/Y scale to 1 and local translation to zero.
    fdiv d18, d18, d22
    fdiv d19, d19, d23
    fsub d16, d16, d20
    fsub d17, d17, d21
    fdiv d16, d16, d24
    fdiv d17, d17, d24
    fmov d2, #8.0
    fadd d16, d16, d2
    fsub d2, d1, d0
    fmul d16, d16, d2
    fmul d17, d17, d2
    fmadd d18, d18, d2, d0
    fmadd d19, d19, d2, d0

    .equ matrix, 0
    .equ matrix_storage, 16
    .equ alignment, 176
    .equ transform, 208
    .equ transform_bytes, 288
    ldp x1, x2, [x26, #0x60]
    adds x3, x1, #transform_bytes
    b.cs .Ltransform_resume
    cmp x2, x3
    b.ls .Ltransform_resume
    header matrix, 0x311c, 0x16c
    add w4, w1, #matrix_storage + 1
    stp w4, w22, [x1, #matrix + 8]
    header matrix_storage, 0x8a1c, 0x9
    add x6, x1, #matrix_storage
    add x4, x6, #24
    stp x4, xzr, [x6, #8]
    mov w4, #32 // Smi(16).
    str w4, [x6, #20]
    str d18, [x6, #24]
    str xzr, [x6, #32]
    stp xzr, xzr, [x6, #40]
    str xzr, [x6, #56]
    str d19, [x6, #64]
    stp xzr, xzr, [x6, #72]
    stp xzr, xzr, [x6, #88]
    str d1, [x6, #104]
    str xzr, [x6, #112]
    stp d16, d17, [x6, #120]
    str xzr, [x6, #136]
    str d1, [x6, #144]
    str xzr, [x6, #152]

    header alignment, 0xf21c, 0x16e
    fmov d2, #-1.0
    stp d2, d2, [x1, #alignment + 8]
    str xzr, [x1, #alignment + 24]
    header transform, 0x851c, 0x1f1
    add x6, x1, #transform
    stp w22, w0, [x6, #8]
    str d0, [x6, #16]
    ldr w4, [x27, #0x1e20] // Native HyperTransform's zero translation.
    str w4, [x6, #24]
    stur d1, [x6, #28]
    stur xzr, [x6, #36]
    stur xzr, [x6, #44]
    add w4, w1, #alignment + 1
    stp w4, w22, [x6, #52]
    add w4, w1, #matrix + 1
    str w4, [x6, #60]
    add w4, w22, #0x20
    stp w4, w22, [x6, #64]
    stp w22, w22, [x6, #72]
    str x3, [x26, #0x60]
    add x0, x6, #1
    mov x15, x29
    ldp x29, x30, [x15], #0x10
    ret
.Lhide:
    fmov d0, xzr
.Ltransform_resume:
    br x17
.size folder_background_transform, .-folder_background_transform

// Before measured bounds are available, use the native builder's centered
// transform, scaled by the same progress.
leaf size
    fmov d0, #1.0
    panel_context .Lsize_resume
    ldur d1, [x0, #0xf]
    fmov d2, #0.75
    fmov d3, #0.25
    fmadd d0, d1, d2, d3
.Lsize_resume:
    br x17
.size folder_background_size, .-folder_background_size

.p2align 3
.Lcolors:
    .double 0.24, 0.682352941, 0.725490196, 0.756862745
    .double 0.57, 0.937254902, 0.976470588, 1.0
    .double 0.75, -0.9921875
.Lfrost_colors:
    .double 0.36, 0.74, 0.76, 0.78
    .double 0.34, 0.94, 0.96, 0.98
    .double 0.75, -0.9921875
.section .note.GNU-stack,"",%progbits
