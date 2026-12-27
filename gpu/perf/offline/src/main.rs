// SPDX-License-Identifier: GPL-3.0-or-later
//! Deterministic opaque-layer replay on the same runtime as gpu-host.
use rt::{
    Device, HeapRange, MemoryClass, PixelFormat, Region, Texture, TextureDescriptor, TexturePlace,
    TextureType, TextureUsage,
};
use std::{hint::black_box, time::Instant};

const W: u32 = 2364;
const H: u32 = 1672;
const SIZE: usize = (W * H * 4) as usize;
const FULL: Region = Region {
    origin: [0; 3],
    size: [W, H, 1],
};

#[derive(Clone, Copy, Debug, PartialEq)]
enum Scene {
    Composite,
    Drag,
    Scroll,
}

#[derive(Clone, Copy, Debug)]
struct Layer {
    id: usize,
    x: u32,
    y: u32,
    w: u32,
    h: u32,
    sy: u32,
}

// Half-open bounds in screen coordinates. Only opaque surfaces can occlude.
#[derive(Clone, Copy)]
struct Rect(u32, u32, u32, u32);
impl Rect {
    fn of(l: Layer) -> Self {
        Self(l.x, l.y, l.x + l.w, l.y + l.h)
    }
    fn intersect(self, b: Self) -> Option<Self> {
        let r = Self(
            self.0.max(b.0),
            self.1.max(b.1),
            self.2.min(b.2),
            self.3.min(b.3),
        );
        (r.0 < r.2 && r.1 < r.3).then_some(r)
    }
    // Partition the remaining pixels into non-overlapping strips.
    fn outside(self, b: Self, mut emit: impl FnMut(Self)) {
        let Some(Self(x, y, r, d)) = self.intersect(b) else {
            emit(self);
            return;
        };
        let Self(left, top, right, bottom) = self;
        if top < y {
            emit(Self(left, top, right, y));
        }
        if d < bottom {
            emit(Self(left, d, right, bottom));
        }
        if left < x {
            emit(Self(left, y, x, d));
        }
        if r < right {
            emit(Self(r, y, right, d));
        }
    }
}

fn layers(scene: Scene, t: u32) -> [Layer; 5] {
    let wave = |period: u32| (t % (period * 2)).abs_diff(period);
    let (x, y) = if scene == Scene::Drag {
        (64 + wave(100) * 9, 110 + wave(64) * 7)
    } else {
        (708, 346)
    };
    let scroll = if scene == Scene::Scroll {
        wave(64) * 12
    } else {
        0
    };
    let phase = if scene == Scene::Composite {
        wave(80)
    } else {
        0
    };
    [
        Layer {
            id: 0,
            x: 0,
            y: 0,
            w: W,
            h: H,
            sy: 0,
        },
        Layer {
            id: 1,
            x: 64 + phase * 3,
            y: 108,
            w: 1440,
            h: 1016,
            sy: 0,
        },
        Layer {
            id: 2,
            x: 568,
            y: 504 - phase * 4,
            w: 1664,
            h: 1072,
            sy: 0,
        },
        Layer {
            id: 3,
            x,
            y,
            w: 1296,
            h: 944,
            sy: 0,
        },
        Layer {
            id: 4,
            x: x + 288,
            y: y + 64,
            w: 992,
            h: 864,
            sy: scroll,
        },
    ]
}

fn descriptor(w: u32, h: u32) -> TextureDescriptor {
    let mut d = TextureDescriptor::new(TextureType::Type2D, PixelFormat::BGRA8Unorm, w, h);
    d.usage = TextureUsage::RENDER_TARGET | TextureUsage::SHADER_READ;
    d.storage_mode = rt::StorageMode::Private;
    d
}

fn pattern(id: usize) -> Vec<u8> {
    let mut bytes = vec![0; SIZE];
    for (n, p) in bytes.chunks_exact_mut(4).enumerate() {
        let (x, y) = (n % W as usize, n / W as usize);
        let stripe = if y % 48 < 5 && x % 512 < 374 { 80 } else { 0 };
        p.copy_from_slice(&[
            (x % 251) as u8,
            (y % 241) as u8,
            (id * 35 + stripe) as u8,
            255,
        ]);
    }
    bytes
}

fn reference(images: &[Vec<u8>], scene: Scene, t: u32) -> Vec<u8> {
    let mut frame = vec![0; SIZE];
    for l in layers(scene, t) {
        for i in 0..l.h {
            let a = ((l.sy + i) * W * 4) as usize;
            let b = (((l.y + i) * W + l.x) * 4) as usize;
            let len = l.w as usize * 4;
            frame[b..b + len].copy_from_slice(&images[l.id][a..a + len]);
        }
    }
    frame
}

struct Replay {
    src: Vec<Texture>,
    composed: Texture,
    output: Texture,
    queue: rt::CommandQueue,
}

impl Replay {
    fn frame(&self, scene: Scene, t: u32, retained: bool) -> (u64, u64, u64) {
        let start = Instant::now();
        let cmd = self.queue.command_buffer().unwrap();
        let mut enc = cmd.blit_command_encoder().unwrap();
        let mut pixels = 0u64;
        let mut copy =
            |src: &Texture, dst: &Texture, sx: u32, sy: u32, x: u32, y: u32, w: u32, h: u32| {
                let at = |x, y| TexturePlace {
                    origin: [x, y, 0],
                    ..Default::default()
                };
                enc.copy_from_texture(src, at(sx, sy), [w, h, 1], dst, at(x, y))
                    .unwrap();
                pixels += u64::from(w) * u64::from(h);
            };
        let now = layers(scene, t);
        let mut paint = |l: Layer, Rect(x, y, r, b): Rect| {
            copy(
                &self.src[l.id],
                &self.composed,
                x - l.x,
                y - l.y + l.sy,
                x,
                y,
                r - x,
                b - y,
            );
        };
        if !retained || t == 0 {
            for l in now {
                paint(l, Rect::of(l));
            }
        } else if scene == Scene::Scroll {
            paint(now[4], Rect::of(now[4]));
        } else {
            let old = layers(scene, t - 1);
            let (first, last) = if scene == Scene::Drag { (3, 3) } else { (1, 2) };
            // In Composite the foreground is stationary. In Drag the panel
            // and its scroll view move together. The old bounds include both.
            let visible = |area: Rect, mut emit: &mut dyn FnMut(Rect)| {
                if scene == Scene::Composite {
                    area.outside(Rect::of(now[3]), &mut emit)
                } else {
                    emit(area)
                }
            };
            for i in first..=last {
                Rect::of(old[i]).outside(Rect::of(now[i]), |strip| {
                    visible(strip, &mut |part| {
                        for l in &now[..first] {
                            if let Some(clip) = part.intersect(Rect::of(*l)) {
                                paint(*l, clip);
                            }
                        }
                    });
                });
            }
            for &l in &now[first..=last] {
                visible(Rect::of(l), &mut |part| paint(l, part));
            }
            if scene == Scene::Drag {
                paint(now[4], Rect::of(now[4]));
            }
        }
        copy(&self.composed, &self.output, 0, 0, 0, 0, W, H);
        enc.end_encoding();
        cmd.commit().unwrap();
        cmd.wait_until_completed().unwrap();
        let ns = start.elapsed().as_nanos() as u64;
        assert_eq!(cmd.error(), None);
        (
            ns,
            cmd.gpu_end_time().saturating_sub(cmd.gpu_start_time()),
            pixels,
        )
    }
    fn check(&self, images: &[Vec<u8>], scene: Scene, t: u32) {
        let want = reference(images, scene, t);
        let mut got = vec![0; SIZE];
        self.output
            .get_bytes(&mut got, u64::from(W * 4), SIZE as u64, FULL, 0, 0)
            .unwrap();
        if let Some(index) = got.iter().zip(&want).position(|(x, y)| x != y) {
            panic!(
                "{scene:?} frame {t} byte {index}: {} != {}",
                got[index], want[index]
            );
        }
    }
}

fn main() {
    let mut args = std::env::args().skip(1);
    let filter = args.next().unwrap_or_default().to_lowercase();
    let frames: u32 = args.next().unwrap_or_else(|| "360".into()).parse().unwrap();
    assert!((1..=100000).contains(&frames));
    let instance = rt::Instance::new(&[]).unwrap();
    let device = instance
        .physical_devices()
        .unwrap()
        .into_iter()
        .find_map(|p| {
            // SAFETY: this instance owns p and stays alive through the query.
            let props = unsafe { instance.raw().1.get_physical_device_properties(p.raw()) };
            let name = props.device_name_as_c_str().unwrap().to_string_lossy();
            if !name.to_lowercase().contains(&filter) {
                return None;
            }
            match Device::new(&p, Default::default()) {
                Ok(d) => {
                    eprintln!("{name}, driver {}, {W}x{H}", props.driver_version);
                    Some(d)
                }
                Err(e) => {
                    eprintln!("{name}: {e}");
                    None
                }
            }
        })
        .expect("no matching Vulkan device opened");
    let d = descriptor(W, H);
    let fit = device.heap_texture_size_and_align(&d).unwrap();
    let class = MemoryClass::Private;
    let block = device
        .take_block(class, class.block_len().max(fit.size))
        .unwrap();
    {
        let heap = HeapRange {
            block: block.id,
            offset: 0,
            len: block.len,
        };
        let composed = device.new_heap_texture_for_views(&d, heap, 0).unwrap();
        let mut shared = d;
        shared.storage_mode = rt::StorageMode::Shared;
        let images: Vec<_> = (0..5).map(pattern).collect();
        let src = images
            .iter()
            .map(|data| {
                let tex = device.new_texture_for_views(&shared).unwrap();
                tex.replace_region(
                    FULL,
                    0,
                    0,
                    rt::HostBytes::from(&data[..]),
                    u64::from(W * 4),
                    SIZE as u64,
                )
                .unwrap();
                tex
            })
            .collect();
        let replay = Replay {
            src,
            composed,
            output: device.new_texture_for_views(&shared).unwrap(),
            queue: device.new_command_queue(3).unwrap(),
        };
        println!("scene,mode,frame,wall_ns,gpu_ns,pixels");
        for scene in [Scene::Composite, Scene::Drag, Scene::Scroll] {
            for retained in [false, true] {
                let mode = if retained { "retained" } else { "full" };
                for t in 0..=101 {
                    replay.frame(scene, t, retained);
                    if matches!(t, 0 | 1 | 64 | 65 | 80 | 81 | 100 | 101) {
                        replay.check(&images, scene, t);
                    }
                }
                let mut rows = Vec::with_capacity(frames as usize);
                for t in 0..frames {
                    rows.push(replay.frame(scene, t, retained));
                }
                replay.check(&images, scene, frames - 1);
                for (t, (ns, gpu, pixels)) in rows.into_iter().enumerate() {
                    println!("{scene:?},{mode},{t},{ns},{gpu},{pixels}");
                }
            }
        }
    }
    device.release_block(block).unwrap();
    // Isolate descriptor lookup cost from the rendered frames.
    let desc = layers(Scene::Scroll, 0).map(|l| descriptor(l.w, l.h));
    for i in 0..200 {
        let start = Instant::now();
        for j in 0..256 {
            black_box(
                device
                    .heap_texture_size_and_align(black_box(&desc[j % desc.len()]))
                    .unwrap(),
            );
        }
        println!("Heap,256queries,{i},{},0,0", start.elapsed().as_nanos());
    }
}
