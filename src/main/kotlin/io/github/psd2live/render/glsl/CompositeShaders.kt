/**
 * SkSL layer-composite blender shader source mirroring BlendMath formulas for the software Skia canvas painter.
 */
package io.github.psd2live.render.glsl

// The layer-composite SkSL blender for the software Skia canvas painter (SkiaRigPainter).
//
// Formulas mirror the pure reference in io.github.psd2live.rig.eval.BlendMath (`compositeReference`)
// and follow public W3C Compositing and Blending Level 1, Porter-Duff, and X Render conjoint/disjoint specs.

private const val COMPOSITE_FUNCTIONS = """
		float lum3(vec3 c) {
			return 0.3 * c.r + 0.59 * c.g + 0.11 * c.b;
		}

		vec3 clipColor3(vec3 c) {
			float l = lum3(c);
			float n = min(c.r, min(c.g, c.b));
			float x = max(c.r, max(c.g, c.b));
			if (n < 0.0) {
				c = l + (c - l) * l / (l - n);
			}
			if (x > 1.0) {
				c = l + (c - l) * (1.0 - l) / (x - l);
			}
			return c;
		}

		vec3 setLum3(vec3 c, float l) {
			return clipColor3(c + (l - lum3(c)));
		}

		float sat3(vec3 c) {
			return max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b));
		}

		vec3 setSat3(vec3 c, float s) {
			float mn = min(c.r, min(c.g, c.b));
			float mx = max(c.r, max(c.g, c.b));
			return (mx > mn) ? (c - mn) * s / (mx - mn) : vec3(0.0);
		}

		float hardLightChannel(float base, float selector) {
			float doubled = 2.0 * selector - 1.0;
			return (selector <= 0.5) ? 2.0 * selector * base : base + doubled - base * doubled;
		}

		float softLightD(float x) {
			return (x <= 0.25) ? ((16.0 * x - 12.0) * x + 4.0) * x : sqrt(x);
		}

		float blendChannel(float b, float s) {
			if (colorMode == 1 || colorMode == 3 || colorMode == 4) {
				//Additive Premultiplied, Additive, Additive Glow
				return min(1.0, b + s);
			}

			if (colorMode == 2 || colorMode == 6) {
				//Multiply
				return b * s;
			}

			if (colorMode == 5) {
				//Darken
				return min(b, s);
			}

			if (colorMode == 7) {
				//Color Burn
				return (b >= 1.0) ? 1.0 : ((s <= 0.0) ? 0.0 : 1.0 - min(1.0, (1.0 - b) / s));
			}

			if (colorMode == 8) {
				//Linear Burn
				return max(0.0, b + s - 1.0);
			}

			if (colorMode == 9) {
				//Lighten
				return max(b, s);
			}

			if (colorMode == 10) {
				//Screen
				return b + s - b * s;
			}

			if (colorMode == 11) {
				//Color Doge
				return (b <= 0.0) ? 0.0 : ((s >= 1.0) ? 1.0 : min(1.0, b / (1.0 - s)));
			}

			if (colorMode == 12) {
				//Overlay
				return hardLightChannel(s, b);
			}

			if (colorMode == 13) {
				//Soft Light
				return (s <= 0.5) ? b - (1.0 - 2.0 * s) * b * (1.0 - b) : b + (2.0 * s - 1.0) * (softLightD(b) - b);
			}

			if (colorMode == 14) {
				//Hard Light
				return hardLightChannel(b, s);
			}

			if (colorMode == 15) {
				//Linear Light
				return clamp(b + 2.0 * s - 1.0, 0.0, 1.0);
			}

			return s;
		}

		vec3 blendColor3(vec3 Cb, vec3 Cs) {
			if (colorMode == 16) {
				return setLum3(setSat3(Cs, sat3(Cb)), lum3(Cb));
			}

			if (colorMode == 17) {
				return setLum3(Cs, lum3(Cb));
			}

			return vec3(blendChannel(Cb.r, Cs.r), blendChannel(Cb.g, Cs.g), blendChannel(Cb.b, Cs.b));
		}

		vec4 compositeLayer(vec4 layer, vec4 dest, vec3 tintMultiply, vec3 tintScreen) {
			float srcA = layer.a;
			float dstA = dest.a;
			vec3 Cs = (srcA > 0.0) ? clamp(layer.rgb / srcA, 0.0, 1.0) : vec3(0.0);
			Cs = Cs * tintMultiply;
			Cs = Cs + tintScreen - Cs * tintScreen;
			vec3 Cb = (dstA > 0.0) ? clamp(dest.rgb / dstA, 0.0, 1.0) : vec3(0.0);
			vec4 outColor;

			if (colorMode == 1 || colorMode == 2 || (alphaMode == 0 && colorMode == 0)) {
				//Repremultiply after tinting.
				vec3 srcPremul = Cs * srcA;

				if (colorMode == 0) {
					//Standard premultiplied source over.
					outColor = vec4(srcPremul + dest.rgb * (1.0 - srcA), srcA + dstA * (1.0 - srcA));
				} else if (colorMode == 1) {
					//Legacy Add
					outColor = vec4(srcPremul + dest.rgb, dstA);
				} else {
					//Legacy Multiply
					outColor = vec4(srcPremul * dest.rgb + dest.rgb * (1.0 - srcA), dstA);
				}
			} else {
				float p0 = srcA * dstA; //Uncorrelated (OVER/ATOP): w == ab, the same as W3C.

				if (alphaMode == 3) {
					//CONJOINT, maximal overlap.
					p0 = min(srcA, dstA);
				} else if (alphaMode == 4) {
					//DISJOINT, minimal overlap.
					p0 = max(srcA + dstA - 1.0, 0.0);
				}

				float w = (srcA > 0.0) ? p0 / srcA : 0.0;
				//W3C Cs' = (1-w)*Cs + w*B(Cb, Cs).  The specification's uncorrelated case has w = ab.
				vec3 mixed = (1.0 - w) * Cs + w * blendColor3(Cb, Cs);

				//Porter-Duff: co = as*Fa*Cs' + ab*Fb*Cb (premultiplied), ao = as*Fa + ab*Fb.  The whole branch expands to p0*B + p1*Cs + p2*Cb with the KHR p-weights for the selected overlap mode.
				float Fa;
				float Fb;

				if (alphaMode == 1) {
					//SRC-ATOP: output keeps canvas alpha (ao = ab)
					Fa = dstA;
					Fb = 1.0 - srcA;
				} else if (alphaMode == 2) {
					//DST-OUT: ao = ab*(1-as); Fa = 0 so 'mixed' is unused.
					Fa = 0.0;
					Fb = 1.0 - srcA;
				} else if (alphaMode == 3) {
					//CONJOINT: ao = max(as, ab)
					Fa = 1.0;
					Fb = (dstA <= 0.0 || srcA >= dstA) ? 0.0 : 1.0 - srcA / dstA;
				} else if (alphaMode == 4) {
					//DISJOINT: ao = min(1, as + ab)
					Fa = 1.0;
					Fb = (dstA <= 0.0) ? 0.0 : min(1.0, (1.0 - srcA) / dstA);
				} else {
					//OVER
					Fa = 1.0;
					Fb = 1.0 - srcA;
				}
				outColor = vec4(srcA * Fa * mixed + dstA * Fb * Cb, srcA * Fa + dstA * Fb);
			}
			//UNORM target, also bounds legacy add.
			return clamp(outColor, 0.0, 1.0);
		}

"""

/**
 * The composite as an SkSL blender, for Skia painters that composite layers the same way (the editor's software
 * canvas): blend a premultiplied source onto a premultiplied destination by the uniforms `colorMode` (0-17) and
 * `alphaMode` (0-4), two 32-bit ints in that order. The source's own colours and opacity are already applied.
 *
 * @return String The SkSL source for `RuntimeEffect.makeForBlender`.
 */
public fun skslCompositeBlender(): String =
	"""
		uniform int colorMode;
		uniform int alphaMode;
""" + COMPOSITE_FUNCTIONS + """
		half4 main(half4 src, half4 dst) {
			return half4(compositeLayer(vec4(src), vec4(dst), vec3(1.0), vec3(0.0)));
		}
"""
