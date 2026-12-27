// minecraft-web by chiikabu (https://github.com/chiikabu)
// One OpenAL device for the TeaVM client and the in-browser JVM. WebAudio owns the context.
(function (root) {
"use strict";

// Persist diagnostics across error reads and device recreation.
let totalErrors = 0, lastError = 0;
function recordError(code) { totalErrors++; lastError = code; }

// Only instantiate the constant tables and DSP implementation on first use.
function loadBackend() {
// LWJGL 3 public enumerants. Keep parameter bounds in sync with the Java shim.
const AL10 = {
	AL_INVALID: -1, AL_NONE: 0, AL_FALSE: 0, AL_TRUE: 1, AL_NO_ERROR: 0, AL_INVALID_NAME: 0xa001,
	AL_INVALID_ENUM: 0xa002, AL_INVALID_VALUE: 0xa003, AL_INVALID_OPERATION: 0xa004, AL_OUT_OF_MEMORY: 0xa005,
	AL_DOPPLER_FACTOR: 0xc000, AL_DISTANCE_MODEL: 0xd000, AL_VENDOR: 0xb001, AL_VERSION: 0xb002,
	AL_RENDERER: 0xb003, AL_EXTENSIONS: 0xb004, AL_INVERSE_DISTANCE: 0xd001,
	AL_INVERSE_DISTANCE_CLAMPED: 0xd002, AL_SOURCE_ABSOLUTE: 0x201, AL_SOURCE_RELATIVE: 0x202,
	AL_POSITION: 0x1004, AL_VELOCITY: 0x1006, AL_GAIN: 0x100a, AL_CONE_INNER_ANGLE: 0x1001,
	AL_CONE_OUTER_ANGLE: 0x1002, AL_PITCH: 0x1003, AL_DIRECTION: 0x1005, AL_LOOPING: 0x1007, AL_BUFFER: 0x1009,
	AL_SOURCE_STATE: 0x1010, AL_CONE_OUTER_GAIN: 0x1022, AL_SOURCE_TYPE: 0x1027, AL_INITIAL: 0x1011,
	AL_PLAYING: 0x1012, AL_PAUSED: 0x1013, AL_STOPPED: 0x1014, AL_ORIENTATION: 0x100f,
	AL_BUFFERS_QUEUED: 0x1015, AL_BUFFERS_PROCESSED: 0x1016, AL_MIN_GAIN: 0x100d, AL_MAX_GAIN: 0x100e,
	AL_REFERENCE_DISTANCE: 0x1020, AL_ROLLOFF_FACTOR: 0x1021, AL_MAX_DISTANCE: 0x1023, AL_FREQUENCY: 0x2001,
	AL_BITS: 0x2002, AL_CHANNELS: 0x2003, AL_SIZE: 0x2004, AL_FORMAT_MONO8: 0x1100, AL_FORMAT_MONO16: 0x1101,
	AL_FORMAT_STEREO8: 0x1102, AL_FORMAT_STEREO16: 0x1103, AL_UNUSED: 0x2010, AL_PENDING: 0x2011,
	AL_PROCESSED: 0x2012,
};
const AL11 = {
	AL_SEC_OFFSET: 0x1024, AL_SAMPLE_OFFSET: 0x1025, AL_BYTE_OFFSET: 0x1026, AL_STATIC: 0x1028,
	AL_STREAMING: 0x1029, AL_UNDETERMINED: 0x1030, AL_ILLEGAL_COMMAND: 0xa004, AL_SPEED_OF_SOUND: 0xc003,
	AL_LINEAR_DISTANCE: 0xd003, AL_LINEAR_DISTANCE_CLAMPED: 0xd004, AL_EXPONENT_DISTANCE: 0xd005,
	AL_EXPONENT_DISTANCE_CLAMPED: 0xd006,
};
const ALC10 = {
	ALC_INVALID: -1, ALC_FALSE: 0, ALC_TRUE: 1, ALC_FREQUENCY: 0x1007, ALC_REFRESH: 0x1008, ALC_SYNC: 0x1009,
	ALC_NO_ERROR: 0, ALC_INVALID_DEVICE: 0xa001, ALC_INVALID_CONTEXT: 0xa002, ALC_INVALID_ENUM: 0xa003,
	ALC_INVALID_VALUE: 0xa004, ALC_OUT_OF_MEMORY: 0xa005, ALC_DEFAULT_DEVICE_SPECIFIER: 0x1004,
	ALC_DEVICE_SPECIFIER: 0x1005, ALC_EXTENSIONS: 0x1006, ALC_MAJOR_VERSION: 0x1000, ALC_MINOR_VERSION: 0x1001,
	ALC_ATTRIBUTES_SIZE: 0x1002, ALC_ALL_ATTRIBUTES: 0x1003,
};
const ALC11 = {
	ALC_MONO_SOURCES: 0x1010, ALC_STEREO_SOURCES: 0x1011, ALC_DEFAULT_ALL_DEVICES_SPECIFIER: 0x1012,
	ALC_ALL_DEVICES_SPECIFIER: 0x1013, ALC_CAPTURE_DEVICE_SPECIFIER: 0x310,
	ALC_CAPTURE_DEFAULT_DEVICE_SPECIFIER: 0x311, ALC_CAPTURE_SAMPLES: 0x312,
};
const EXTEfx = {
	ALC_EFX_MAJOR_VERSION: 0x20001, ALC_EFX_MINOR_VERSION: 0x20002, ALC_MAX_AUXILIARY_SENDS: 0x20003,
	AL_METERS_PER_UNIT: 0x20004, AL_DIRECT_FILTER: 0x20005, AL_AUXILIARY_SEND_FILTER: 0x20006,
	AL_AIR_ABSORPTION_FACTOR: 0x20007, AL_ROOM_ROLLOFF_FACTOR: 0x20008, AL_CONE_OUTER_GAINHF: 0x20009,
	AL_DIRECT_FILTER_GAINHF_AUTO: 0x2000a, AL_AUXILIARY_SEND_FILTER_GAIN_AUTO: 0x2000b,
	AL_AUXILIARY_SEND_FILTER_GAINHF_AUTO: 0x2000c, AL_EFFECTSLOT_NULL: 0, AL_EFFECTSLOT_EFFECT: 1,
	AL_EFFECTSLOT_GAIN: 2, AL_EFFECTSLOT_AUXILIARY_SEND_AUTO: 3, AL_REVERB_DENSITY: 1, AL_REVERB_DIFFUSION: 2,
	AL_REVERB_GAIN: 3, AL_REVERB_GAINHF: 4, AL_REVERB_DECAY_TIME: 5, AL_REVERB_DECAY_HFRATIO: 6,
	AL_REVERB_REFLECTIONS_GAIN: 7, AL_REVERB_REFLECTIONS_DELAY: 8, AL_REVERB_LATE_REVERB_GAIN: 9,
	AL_REVERB_LATE_REVERB_DELAY: 10, AL_REVERB_AIR_ABSORPTION_GAINHF: 11, AL_REVERB_ROOM_ROLLOFF_FACTOR: 12,
	AL_REVERB_DECAY_HFLIMIT: 13, AL_EAXREVERB_DENSITY: 1, AL_EAXREVERB_DIFFUSION: 2, AL_EAXREVERB_GAIN: 3,
	AL_EAXREVERB_GAINHF: 4, AL_EAXREVERB_GAINLF: 5, AL_EAXREVERB_DECAY_TIME: 6, AL_EAXREVERB_DECAY_HFRATIO: 7,
	AL_EAXREVERB_DECAY_LFRATIO: 8, AL_EAXREVERB_REFLECTIONS_GAIN: 9, AL_EAXREVERB_REFLECTIONS_DELAY: 10,
	AL_EAXREVERB_REFLECTIONS_PAN: 11, AL_EAXREVERB_LATE_REVERB_GAIN: 12, AL_EAXREVERB_LATE_REVERB_DELAY: 13,
	AL_EAXREVERB_LATE_REVERB_PAN: 14, AL_EAXREVERB_ECHO_TIME: 15, AL_EAXREVERB_ECHO_DEPTH: 16,
	AL_EAXREVERB_MODULATION_TIME: 17, AL_EAXREVERB_MODULATION_DEPTH: 18,
	AL_EAXREVERB_AIR_ABSORPTION_GAINHF: 19, AL_EAXREVERB_HFREFERENCE: 20, AL_EAXREVERB_LFREFERENCE: 21,
	AL_EAXREVERB_ROOM_ROLLOFF_FACTOR: 22, AL_EAXREVERB_DECAY_HFLIMIT: 23, AL_CHORUS_WAVEFORM: 1,
	AL_CHORUS_PHASE: 2, AL_CHORUS_RATE: 3, AL_CHORUS_DEPTH: 4, AL_CHORUS_FEEDBACK: 5, AL_CHORUS_DELAY: 6,
	AL_DISTORTION_EDGE: 1, AL_DISTORTION_GAIN: 2, AL_DISTORTION_LOWPASS_CUTOFF: 3, AL_DISTORTION_EQCENTER: 4,
	AL_DISTORTION_EQBANDWIDTH: 5, AL_ECHO_DELAY: 1, AL_ECHO_LRDELAY: 2, AL_ECHO_DAMPING: 3,
	AL_ECHO_FEEDBACK: 4, AL_ECHO_SPREAD: 5, AL_FLANGER_WAVEFORM: 1, AL_FLANGER_PHASE: 2, AL_FLANGER_RATE: 3,
	AL_FLANGER_DEPTH: 4, AL_FLANGER_FEEDBACK: 5, AL_FLANGER_DELAY: 6, AL_FREQUENCY_SHIFTER_FREQUENCY: 1,
	AL_FREQUENCY_SHIFTER_LEFT_DIRECTION: 2, AL_FREQUENCY_SHIFTER_RIGHT_DIRECTION: 3, AL_VOCMORPHER_PHONEMEA: 1,
	AL_VOCMORPHER_PHONEMEA_COARSE_TUNING: 2, AL_VOCMORPHER_PHONEMEB: 3,
	AL_VOCMORPHER_PHONEMEB_COARSE_TUNING: 4, AL_VOCMORPHER_WAVEFORM: 5, AL_VOCMORPHER_RATE: 6,
	AL_PITCH_SHIFTER_COARSE_TUNE: 1, AL_PITCH_SHIFTER_FINE_TUNE: 2, AL_RING_MODULATOR_FREQUENCY: 1,
	AL_RING_MODULATOR_HIGHPASS_CUTOFF: 2, AL_RING_MODULATOR_WAVEFORM: 3, AL_AUTOWAH_ATTACK_TIME: 1,
	AL_AUTOWAH_RELEASE_TIME: 2, AL_AUTOWAH_RESONANCE: 3, AL_AUTOWAH_PEAK_GAIN: 4, AL_COMPRESSOR_ONOFF: 1,
	AL_EQUALIZER_LOW_GAIN: 1, AL_EQUALIZER_LOW_CUTOFF: 2, AL_EQUALIZER_MID1_GAIN: 3,
	AL_EQUALIZER_MID1_CENTER: 4, AL_EQUALIZER_MID1_WIDTH: 5, AL_EQUALIZER_MID2_GAIN: 6,
	AL_EQUALIZER_MID2_CENTER: 7, AL_EQUALIZER_MID2_WIDTH: 8, AL_EQUALIZER_HIGH_GAIN: 9,
	AL_EQUALIZER_HIGH_CUTOFF: 10, AL_EFFECT_FIRST_PARAMETER: 0, AL_EFFECT_LAST_PARAMETER: 0x8000,
	AL_EFFECT_TYPE: 0x8001, AL_EFFECT_NULL: 0, AL_EFFECT_REVERB: 1, AL_EFFECT_CHORUS: 2,
	AL_EFFECT_DISTORTION: 3, AL_EFFECT_ECHO: 4, AL_EFFECT_FLANGER: 5, AL_EFFECT_FREQUENCY_SHIFTER: 6,
	AL_EFFECT_VOCAL_MORPHER: 7, AL_EFFECT_PITCH_SHIFTER: 8, AL_EFFECT_RING_MODULATOR: 9, AL_EFFECT_AUTOWAH: 10,
	AL_EFFECT_COMPRESSOR: 11, AL_EFFECT_EQUALIZER: 12, AL_EFFECT_EAXREVERB: 0x8000, AL_LOWPASS_GAIN: 1,
	AL_LOWPASS_GAINHF: 2, AL_HIGHPASS_GAIN: 1, AL_HIGHPASS_GAINLF: 2, AL_BANDPASS_GAIN: 1,
	AL_BANDPASS_GAINLF: 2, AL_BANDPASS_GAINHF: 3, AL_FILTER_FIRST_PARAMETER: 0,
	AL_FILTER_LAST_PARAMETER: 0x8000, AL_FILTER_TYPE: 0x8001, AL_FILTER_NULL: 0, AL_FILTER_LOWPASS: 1,
	AL_FILTER_HIGHPASS: 2, AL_FILTER_BANDPASS: 3, AL_MIN_AIR_ABSORPTION_FACTOR: 0.0,
	AL_MAX_AIR_ABSORPTION_FACTOR: 10.0, AL_DEFAULT_AIR_ABSORPTION_FACTOR: 0.0, AL_MIN_ROOM_ROLLOFF_FACTOR: 0.0,
	AL_MAX_ROOM_ROLLOFF_FACTOR: 10.0, AL_DEFAULT_ROOM_ROLLOFF_FACTOR: 0.0, AL_MIN_CONE_OUTER_GAINHF: 0.0,
	AL_MAX_CONE_OUTER_GAINHF: 1.0, AL_DEFAULT_CONE_OUTER_GAINHF: 1.0, AL_MIN_DIRECT_FILTER_GAINHF_AUTO: 0,
	AL_MAX_DIRECT_FILTER_GAINHF_AUTO: 1, AL_DEFAULT_DIRECT_FILTER_GAINHF_AUTO: 1,
	AL_MIN_AUXILIARY_SEND_FILTER_GAIN_AUTO: 0, AL_MAX_AUXILIARY_SEND_FILTER_GAIN_AUTO: 1,
	AL_DEFAULT_AUXILIARY_SEND_FILTER_GAIN_AUTO: 1, AL_MIN_AUXILIARY_SEND_FILTER_GAINHF_AUTO: 0,
	AL_MAX_AUXILIARY_SEND_FILTER_GAINHF_AUTO: 1, AL_DEFAULT_AUXILIARY_SEND_FILTER_GAINHF_AUTO: 1,
	AL_MIN_METERS_PER_UNIT: 1.4E-45, AL_MAX_METERS_PER_UNIT: 3.4028235E38, AL_DEFAULT_METERS_PER_UNIT: 1.0,
	AL_REVERB_MIN_DENSITY: 0.0, AL_REVERB_MAX_DENSITY: 1.0, AL_REVERB_DEFAULT_DENSITY: 1.0,
	AL_REVERB_MIN_DIFFUSION: 0.0, AL_REVERB_MAX_DIFFUSION: 1.0, AL_REVERB_DEFAULT_DIFFUSION: 1.0,
	AL_REVERB_MIN_GAIN: 0.0, AL_REVERB_MAX_GAIN: 1.0, AL_REVERB_DEFAULT_GAIN: 0.32, AL_REVERB_MIN_GAINHF: 0.0,
	AL_REVERB_MAX_GAINHF: 1.0, AL_REVERB_DEFAULT_GAINHF: 0.89, AL_REVERB_MIN_DECAY_TIME: 0.1,
	AL_REVERB_MAX_DECAY_TIME: 20.0, AL_REVERB_DEFAULT_DECAY_TIME: 1.49, AL_REVERB_MIN_DECAY_HFRATIO: 0.1,
	AL_REVERB_MAX_DECAY_HFRATIO: 2.0, AL_REVERB_DEFAULT_DECAY_HFRATIO: 0.83,
	AL_REVERB_MIN_REFLECTIONS_GAIN: 0.0, AL_REVERB_MAX_REFLECTIONS_GAIN: 3.16,
	AL_REVERB_DEFAULT_REFLECTIONS_GAIN: 0.05, AL_REVERB_MIN_REFLECTIONS_DELAY: 0.0,
	AL_REVERB_MAX_REFLECTIONS_DELAY: 0.3, AL_REVERB_DEFAULT_REFLECTIONS_DELAY: 0.007,
	AL_REVERB_MIN_LATE_REVERB_GAIN: 0.0, AL_REVERB_MAX_LATE_REVERB_GAIN: 10.0,
	AL_REVERB_DEFAULT_LATE_REVERB_GAIN: 1.26, AL_REVERB_MIN_LATE_REVERB_DELAY: 0.0,
	AL_REVERB_MAX_LATE_REVERB_DELAY: 0.1, AL_REVERB_DEFAULT_LATE_REVERB_DELAY: 0.011,
	AL_REVERB_MIN_AIR_ABSORPTION_GAINHF: 0.892, AL_REVERB_MAX_AIR_ABSORPTION_GAINHF: 1.0,
	AL_REVERB_DEFAULT_AIR_ABSORPTION_GAINHF: 0.994, AL_REVERB_MIN_ROOM_ROLLOFF_FACTOR: 0.0,
	AL_REVERB_MAX_ROOM_ROLLOFF_FACTOR: 10.0, AL_REVERB_DEFAULT_ROOM_ROLLOFF_FACTOR: 0.0,
	AL_REVERB_MIN_DECAY_HFLIMIT: 0, AL_REVERB_MAX_DECAY_HFLIMIT: 1, AL_REVERB_DEFAULT_DECAY_HFLIMIT: 1,
	AL_EAXREVERB_MIN_DENSITY: 0.0, AL_EAXREVERB_MAX_DENSITY: 1.0, AL_EAXREVERB_DEFAULT_DENSITY: 1.0,
	AL_EAXREVERB_MIN_DIFFUSION: 0.0, AL_EAXREVERB_MAX_DIFFUSION: 1.0, AL_EAXREVERB_DEFAULT_DIFFUSION: 1.0,
	AL_EAXREVERB_MIN_GAIN: 0.0, AL_EAXREVERB_MAX_GAIN: 1.0, AL_EAXREVERB_DEFAULT_GAIN: 0.32,
	AL_EAXREVERB_MIN_GAINHF: 0.0, AL_EAXREVERB_MAX_GAINHF: 1.0, AL_EAXREVERB_DEFAULT_GAINHF: 0.89,
	AL_EAXREVERB_MIN_GAINLF: 0.0, AL_EAXREVERB_MAX_GAINLF: 1.0, AL_EAXREVERB_DEFAULT_GAINLF: 1.0,
	AL_EAXREVERB_MIN_DECAY_TIME: 0.1, AL_EAXREVERB_MAX_DECAY_TIME: 20.0, AL_EAXREVERB_DEFAULT_DECAY_TIME: 1.49,
	AL_EAXREVERB_MIN_DECAY_HFRATIO: 0.1, AL_EAXREVERB_MAX_DECAY_HFRATIO: 2.0,
	AL_EAXREVERB_DEFAULT_DECAY_HFRATIO: 0.83, AL_EAXREVERB_MIN_DECAY_LFRATIO: 0.1,
	AL_EAXREVERB_MAX_DECAY_LFRATIO: 2.0, AL_EAXREVERB_DEFAULT_DECAY_LFRATIO: 1.0,
	AL_EAXREVERB_MIN_REFLECTIONS_GAIN: 0.0, AL_EAXREVERB_MAX_REFLECTIONS_GAIN: 3.16,
	AL_EAXREVERB_DEFAULT_REFLECTIONS_GAIN: 0.05, AL_EAXREVERB_MIN_REFLECTIONS_DELAY: 0.0,
	AL_EAXREVERB_MAX_REFLECTIONS_DELAY: 0.3, AL_EAXREVERB_DEFAULT_REFLECTIONS_DELAY: 0.007,
	AL_EAXREVERB_DEFAULT_REFLECTIONS_PAN_XYZ: 0.0, AL_EAXREVERB_MIN_LATE_REVERB_GAIN: 0.0,
	AL_EAXREVERB_MAX_LATE_REVERB_GAIN: 10.0, AL_EAXREVERB_DEFAULT_LATE_REVERB_GAIN: 1.26,
	AL_EAXREVERB_MIN_LATE_REVERB_DELAY: 0.0, AL_EAXREVERB_MAX_LATE_REVERB_DELAY: 0.1,
	AL_EAXREVERB_DEFAULT_LATE_REVERB_DELAY: 0.011, AL_EAXREVERB_DEFAULT_LATE_REVERB_PAN_XYZ: 0.0,
	AL_EAXREVERB_MIN_ECHO_TIME: 0.075, AL_EAXREVERB_MAX_ECHO_TIME: 0.25, AL_EAXREVERB_DEFAULT_ECHO_TIME: 0.25,
	AL_EAXREVERB_MIN_ECHO_DEPTH: 0.0, AL_EAXREVERB_MAX_ECHO_DEPTH: 1.0, AL_EAXREVERB_DEFAULT_ECHO_DEPTH: 0.0,
	AL_EAXREVERB_MIN_MODULATION_TIME: 0.04, AL_EAXREVERB_MAX_MODULATION_TIME: 4.0,
	AL_EAXREVERB_DEFAULT_MODULATION_TIME: 0.25, AL_EAXREVERB_MIN_MODULATION_DEPTH: 0.0,
	AL_EAXREVERB_MAX_MODULATION_DEPTH: 1.0, AL_EAXREVERB_DEFAULT_MODULATION_DEPTH: 0.0,
	AL_EAXREVERB_MIN_AIR_ABSORPTION_GAINHF: 0.892, AL_EAXREVERB_MAX_AIR_ABSORPTION_GAINHF: 1.0,
	AL_EAXREVERB_DEFAULT_AIR_ABSORPTION_GAINHF: 0.994, AL_EAXREVERB_MIN_HFREFERENCE: 1000.0,
	AL_EAXREVERB_MAX_HFREFERENCE: 20000.0, AL_EAXREVERB_DEFAULT_HFREFERENCE: 5000.0,
	AL_EAXREVERB_MIN_LFREFERENCE: 20.0, AL_EAXREVERB_MAX_LFREFERENCE: 1000.0,
	AL_EAXREVERB_DEFAULT_LFREFERENCE: 250.0, AL_EAXREVERB_MIN_ROOM_ROLLOFF_FACTOR: 0.0,
	AL_EAXREVERB_MAX_ROOM_ROLLOFF_FACTOR: 10.0, AL_EAXREVERB_DEFAULT_ROOM_ROLLOFF_FACTOR: 0.0,
	AL_EAXREVERB_MIN_DECAY_HFLIMIT: 0, AL_EAXREVERB_MAX_DECAY_HFLIMIT: 1,
	AL_EAXREVERB_DEFAULT_DECAY_HFLIMIT: 1, AL_CHORUS_WAVEFORM_SINUSOID: 0, AL_CHORUS_WAVEFORM_TRIANGLE: 1,
	AL_CHORUS_MIN_WAVEFORM: 0, AL_CHORUS_MAX_WAVEFORM: 1, AL_CHORUS_DEFAULT_WAVEFORM: 1,
	AL_CHORUS_MIN_PHASE: -180, AL_CHORUS_MAX_PHASE: 180, AL_CHORUS_DEFAULT_PHASE: 90, AL_CHORUS_MIN_RATE: 0.0,
	AL_CHORUS_MAX_RATE: 10.0, AL_CHORUS_DEFAULT_RATE: 1.1, AL_CHORUS_MIN_DEPTH: 0.0, AL_CHORUS_MAX_DEPTH: 1.0,
	AL_CHORUS_DEFAULT_DEPTH: 0.1, AL_CHORUS_MIN_FEEDBACK: -1.0, AL_CHORUS_MAX_FEEDBACK: 1.0,
	AL_CHORUS_DEFAULT_FEEDBACK: 0.25, AL_CHORUS_MIN_DELAY: 0.0, AL_CHORUS_MAX_DELAY: 0.016,
	AL_CHORUS_DEFAULT_DELAY: 0.016, AL_DISTORTION_MIN_EDGE: 0.0, AL_DISTORTION_MAX_EDGE: 1.0,
	AL_DISTORTION_DEFAULT_EDGE: 0.2, AL_DISTORTION_MIN_GAIN: 0.01, AL_DISTORTION_MAX_GAIN: 1.0,
	AL_DISTORTION_DEFAULT_GAIN: 0.05, AL_DISTORTION_MIN_LOWPASS_CUTOFF: 80.0,
	AL_DISTORTION_MAX_LOWPASS_CUTOFF: 24000.0, AL_DISTORTION_DEFAULT_LOWPASS_CUTOFF: 8000.0,
	AL_DISTORTION_MIN_EQCENTER: 80.0, AL_DISTORTION_MAX_EQCENTER: 24000.0,
	AL_DISTORTION_DEFAULT_EQCENTER: 3600.0, AL_DISTORTION_MIN_EQBANDWIDTH: 80.0,
	AL_DISTORTION_MAX_EQBANDWIDTH: 24000.0, AL_DISTORTION_DEFAULT_EQBANDWIDTH: 3600.0, AL_ECHO_MIN_DELAY: 0.0,
	AL_ECHO_MAX_DELAY: 0.207, AL_ECHO_DEFAULT_DELAY: 0.1, AL_ECHO_MIN_LRDELAY: 0.0, AL_ECHO_MAX_LRDELAY: 0.404,
	AL_ECHO_DEFAULT_LRDELAY: 0.1, AL_ECHO_MIN_DAMPING: 0.0, AL_ECHO_MAX_DAMPING: 0.99,
	AL_ECHO_DEFAULT_DAMPING: 0.5, AL_ECHO_MIN_FEEDBACK: 0.0, AL_ECHO_MAX_FEEDBACK: 1.0,
	AL_ECHO_DEFAULT_FEEDBACK: 0.5, AL_ECHO_MIN_SPREAD: -1.0, AL_ECHO_MAX_SPREAD: 1.0,
	AL_ECHO_DEFAULT_SPREAD: -1.0, AL_FLANGER_WAVEFORM_SINUSOID: 0, AL_FLANGER_WAVEFORM_TRIANGLE: 1,
	AL_FLANGER_MIN_WAVEFORM: 0, AL_FLANGER_MAX_WAVEFORM: 1, AL_FLANGER_DEFAULT_WAVEFORM: 1,
	AL_FLANGER_MIN_PHASE: -180, AL_FLANGER_MAX_PHASE: 180, AL_FLANGER_DEFAULT_PHASE: 0,
	AL_FLANGER_MIN_RATE: 0.0, AL_FLANGER_MAX_RATE: 10.0, AL_FLANGER_DEFAULT_RATE: 0.27,
	AL_FLANGER_MIN_DEPTH: 0.0, AL_FLANGER_MAX_DEPTH: 1.0, AL_FLANGER_DEFAULT_DEPTH: 1.0,
	AL_FLANGER_MIN_FEEDBACK: -1.0, AL_FLANGER_MAX_FEEDBACK: 1.0, AL_FLANGER_DEFAULT_FEEDBACK: -0.5,
	AL_FLANGER_MIN_DELAY: 0.0, AL_FLANGER_MAX_DELAY: 0.004, AL_FLANGER_DEFAULT_DELAY: 0.002,
	AL_FREQUENCY_SHIFTER_MIN_FREQUENCY: 0.0, AL_FREQUENCY_SHIFTER_MAX_FREQUENCY: 24000.0,
	AL_FREQUENCY_SHIFTER_DEFAULT_FREQUENCY: 0.0, AL_FREQUENCY_SHIFTER_MIN_LEFT_DIRECTION: 0,
	AL_FREQUENCY_SHIFTER_MAX_LEFT_DIRECTION: 2, AL_FREQUENCY_SHIFTER_DEFAULT_LEFT_DIRECTION: 0,
	AL_FREQUENCY_SHIFTER_DIRECTION_DOWN: 0, AL_FREQUENCY_SHIFTER_DIRECTION_UP: 1,
	AL_FREQUENCY_SHIFTER_DIRECTION_OFF: 2, AL_FREQUENCY_SHIFTER_MIN_RIGHT_DIRECTION: 0,
	AL_FREQUENCY_SHIFTER_MAX_RIGHT_DIRECTION: 2, AL_FREQUENCY_SHIFTER_DEFAULT_RIGHT_DIRECTION: 0,
	AL_VOCAL_MORPHER_MIN_PHONEMEA: 0, AL_VOCAL_MORPHER_MAX_PHONEMEA: 29, AL_VOCAL_MORPHER_DEFAULT_PHONEMEA: 0,
	AL_VOCAL_MORPHER_MIN_PHONEMEA_COARSE_TUNING: -24, AL_VOCAL_MORPHER_MAX_PHONEMEA_COARSE_TUNING: 24,
	AL_VOCAL_MORPHER_DEFAULT_PHONEMEA_COARSE_TUNING: 0, AL_VOCAL_MORPHER_MIN_PHONEMEB: 0,
	AL_VOCAL_MORPHER_MAX_PHONEMEB: 29, AL_VOCAL_MORPHER_DEFAULT_PHONEMEB: 10,
	AL_VOCAL_MORPHER_MIN_PHONEMEB_COARSE_TUNING: -24, AL_VOCAL_MORPHER_MAX_PHONEMEB_COARSE_TUNING: 24,
	AL_VOCAL_MORPHER_DEFAULT_PHONEMEB_COARSE_TUNING: 0, AL_VOCAL_MORPHER_PHONEME_A: 0,
	AL_VOCAL_MORPHER_PHONEME_E: 1, AL_VOCAL_MORPHER_PHONEME_I: 2, AL_VOCAL_MORPHER_PHONEME_O: 3,
	AL_VOCAL_MORPHER_PHONEME_U: 4, AL_VOCAL_MORPHER_PHONEME_AA: 5, AL_VOCAL_MORPHER_PHONEME_AE: 6,
	AL_VOCAL_MORPHER_PHONEME_AH: 7, AL_VOCAL_MORPHER_PHONEME_AO: 8, AL_VOCAL_MORPHER_PHONEME_EH: 9,
	AL_VOCAL_MORPHER_PHONEME_ER: 10, AL_VOCAL_MORPHER_PHONEME_IH: 11, AL_VOCAL_MORPHER_PHONEME_IY: 12,
	AL_VOCAL_MORPHER_PHONEME_UH: 13, AL_VOCAL_MORPHER_PHONEME_UW: 14, AL_VOCAL_MORPHER_PHONEME_B: 15,
	AL_VOCAL_MORPHER_PHONEME_D: 16, AL_VOCAL_MORPHER_PHONEME_F: 17, AL_VOCAL_MORPHER_PHONEME_G: 18,
	AL_VOCAL_MORPHER_PHONEME_J: 19, AL_VOCAL_MORPHER_PHONEME_K: 20, AL_VOCAL_MORPHER_PHONEME_L: 21,
	AL_VOCAL_MORPHER_PHONEME_M: 22, AL_VOCAL_MORPHER_PHONEME_N: 23, AL_VOCAL_MORPHER_PHONEME_P: 24,
	AL_VOCAL_MORPHER_PHONEME_R: 25, AL_VOCAL_MORPHER_PHONEME_S: 26, AL_VOCAL_MORPHER_PHONEME_T: 27,
	AL_VOCAL_MORPHER_PHONEME_V: 28, AL_VOCAL_MORPHER_PHONEME_Z: 29, AL_VOCAL_MORPHER_WAVEFORM_SINUSOID: 0,
	AL_VOCAL_MORPHER_WAVEFORM_TRIANGLE: 1, AL_VOCAL_MORPHER_WAVEFORM_SAWTOOTH: 2,
	AL_VOCAL_MORPHER_MIN_WAVEFORM: 0, AL_VOCAL_MORPHER_MAX_WAVEFORM: 2, AL_VOCAL_MORPHER_DEFAULT_WAVEFORM: 0,
	AL_VOCAL_MORPHER_MIN_RATE: 0.0, AL_VOCAL_MORPHER_MAX_RATE: 10.0, AL_VOCAL_MORPHER_DEFAULT_RATE: 1.41,
	AL_PITCH_SHIFTER_MIN_COARSE_TUNE: -12, AL_PITCH_SHIFTER_MAX_COARSE_TUNE: 12,
	AL_PITCH_SHIFTER_DEFAULT_COARSE_TUNE: 12, AL_PITCH_SHIFTER_MIN_FINE_TUNE: -50,
	AL_PITCH_SHIFTER_MAX_FINE_TUNE: 50, AL_PITCH_SHIFTER_DEFAULT_FINE_TUNE: 0,
	AL_RING_MODULATOR_MIN_FREQUENCY: 0.0, AL_RING_MODULATOR_MAX_FREQUENCY: 8000.0,
	AL_RING_MODULATOR_DEFAULT_FREQUENCY: 440.0, AL_RING_MODULATOR_MIN_HIGHPASS_CUTOFF: 0.0,
	AL_RING_MODULATOR_MAX_HIGHPASS_CUTOFF: 24000.0, AL_RING_MODULATOR_DEFAULT_HIGHPASS_CUTOFF: 800.0,
	AL_RING_MODULATOR_SINUSOID: 0, AL_RING_MODULATOR_SAWTOOTH: 1, AL_RING_MODULATOR_SQUARE: 2,
	AL_RING_MODULATOR_MIN_WAVEFORM: 0, AL_RING_MODULATOR_MAX_WAVEFORM: 2,
	AL_RING_MODULATOR_DEFAULT_WAVEFORM: 0, AL_AUTOWAH_MIN_ATTACK_TIME: 1.0E-4, AL_AUTOWAH_MAX_ATTACK_TIME: 1.0,
	AL_AUTOWAH_DEFAULT_ATTACK_TIME: 0.06, AL_AUTOWAH_MIN_RELEASE_TIME: 1.0E-4,
	AL_AUTOWAH_MAX_RELEASE_TIME: 1.0, AL_AUTOWAH_DEFAULT_RELEASE_TIME: 0.06, AL_AUTOWAH_MIN_RESONANCE: 2.0,
	AL_AUTOWAH_MAX_RESONANCE: 1000.0, AL_AUTOWAH_DEFAULT_RESONANCE: 1000.0, AL_AUTOWAH_MIN_PEAK_GAIN: 3.0E-5,
	AL_AUTOWAH_MAX_PEAK_GAIN: 31621.0, AL_AUTOWAH_DEFAULT_PEAK_GAIN: 11.22, AL_COMPRESSOR_MIN_ONOFF: 0,
	AL_COMPRESSOR_MAX_ONOFF: 1, AL_COMPRESSOR_DEFAULT_ONOFF: 1, AL_EQUALIZER_MIN_LOW_GAIN: 0.126,
	AL_EQUALIZER_MAX_LOW_GAIN: 7.943, AL_EQUALIZER_DEFAULT_LOW_GAIN: 1.0, AL_EQUALIZER_MIN_LOW_CUTOFF: 50.0,
	AL_EQUALIZER_MAX_LOW_CUTOFF: 800.0, AL_EQUALIZER_DEFAULT_LOW_CUTOFF: 200.0,
	AL_EQUALIZER_MIN_MID1_GAIN: 0.126, AL_EQUALIZER_MAX_MID1_GAIN: 7.943, AL_EQUALIZER_DEFAULT_MID1_GAIN: 1.0,
	AL_EQUALIZER_MIN_MID1_CENTER: 200.0, AL_EQUALIZER_MAX_MID1_CENTER: 3000.0,
	AL_EQUALIZER_DEFAULT_MID1_CENTER: 500.0, AL_EQUALIZER_MIN_MID1_WIDTH: 0.01,
	AL_EQUALIZER_MAX_MID1_WIDTH: 1.0, AL_EQUALIZER_DEFAULT_MID1_WIDTH: 1.0, AL_EQUALIZER_MIN_MID2_GAIN: 0.126,
	AL_EQUALIZER_MAX_MID2_GAIN: 7.943, AL_EQUALIZER_DEFAULT_MID2_GAIN: 1.0,
	AL_EQUALIZER_MIN_MID2_CENTER: 1000.0, AL_EQUALIZER_MAX_MID2_CENTER: 8000.0,
	AL_EQUALIZER_DEFAULT_MID2_CENTER: 3000.0, AL_EQUALIZER_MIN_MID2_WIDTH: 0.01,
	AL_EQUALIZER_MAX_MID2_WIDTH: 1.0, AL_EQUALIZER_DEFAULT_MID2_WIDTH: 1.0, AL_EQUALIZER_MIN_HIGH_GAIN: 0.126,
	AL_EQUALIZER_MAX_HIGH_GAIN: 7.943, AL_EQUALIZER_DEFAULT_HIGH_GAIN: 1.0,
	AL_EQUALIZER_MIN_HIGH_CUTOFF: 4000.0, AL_EQUALIZER_MAX_HIGH_CUTOFF: 16000.0,
	AL_EQUALIZER_DEFAULT_HIGH_CUTOFF: 6000.0, AL_LOWPASS_MIN_GAIN: 0.0, AL_LOWPASS_MAX_GAIN: 1.0,
	AL_LOWPASS_DEFAULT_GAIN: 1.0, AL_LOWPASS_MIN_GAINHF: 0.0, AL_LOWPASS_MAX_GAINHF: 1.0,
	AL_LOWPASS_DEFAULT_GAINHF: 1.0, AL_HIGHPASS_MIN_GAIN: 0.0, AL_HIGHPASS_MAX_GAIN: 1.0,
	AL_HIGHPASS_DEFAULT_GAIN: 1.0, AL_HIGHPASS_MIN_GAINLF: 0.0, AL_HIGHPASS_MAX_GAINLF: 1.0,
	AL_HIGHPASS_DEFAULT_GAINLF: 1.0, AL_BANDPASS_MIN_GAIN: 0.0, AL_BANDPASS_MAX_GAIN: 1.0,
	AL_BANDPASS_DEFAULT_GAIN: 1.0, AL_BANDPASS_MIN_GAINHF: 0.0, AL_BANDPASS_MAX_GAINHF: 1.0,
	AL_BANDPASS_DEFAULT_GAINHF: 1.0, AL_BANDPASS_MIN_GAINLF: 0.0, AL_BANDPASS_MAX_GAINLF: 1.0,
	AL_BANDPASS_DEFAULT_GAINLF: 1.0,
};

const E = EXTEfx, A = AL10, C = ALC10;
const SENDS = 4, SLOT = "AuxiliaryEffectSlot";
const MONO = 96, STEREO = 12;
const AL_SOURCE_DISTANCE_MODEL = 0x200;
const AL_EXTENSIONS = "AL_EXT_EFX AL_EXT_source_distance_model AL_EXT_LINEAR_DISTANCE";
const alExtensions = new Set(AL_EXTENSIONS.toLowerCase().split(" "));
const ALC_NUM_HRTF_SPECIFIERS_SOFT = 0x1994, ALC_OUTPUT_LIMITER_SOFT = 0x199a;
let nextHandle = 1;
const clamp = (x, min, max) => Math.min(max, Math.max(min, x));

const paramTargets = new WeakMap();
function smooth(ctx, param, value, initial, eps = 0) {
	const prev = paramTargets.get(param);
	if (!initial && prev !== undefined && (value === prev || (value !== 0 && Math.abs(value - prev) <= eps))) return false;
	paramTargets.set(param, value);
	if (initial || !param.setTargetAtTime) param.value = value;
	if (param.setTargetAtTime) {
		if (!initial && param.cancelScheduledValues) param.cancelScheduledValues(ctx.currentTime);
		param.setTargetAtTime(value, ctx.currentTime, 0.015);
	}
	return true;
}

// Each bind copies the current filter properties. Mods reuse a small number of
// filter names as scratch space, even for simultaneously playing sounds.
function tune(ctx, route, initial, amount, hf) {
	const f = route.filter, node = route.biquad;
	const gain = amount * (f ? f.gain : 1);
	smooth(ctx, route.gain.gain, gain, initial, gain === 1 ? 0 : 0.001);
	if (!node) return;
	const nextType = ["", "lowpass", "highpass", "bandpass"][f.type];
	if (node.type !== nextType) node.type = nextType;
	const high = Math.min(20000, ctx.sampleRate * 0.49);
	// Log-frequency interpolation, with unity at the edge of the audible band.
	const upper = 20 * Math.pow(high / 20, Math.sqrt(f.hf * hf));
	const lower = 20 * Math.pow(high / 20, 1 - Math.sqrt(f.lf));
	const cutoff = clamp(f.type === 1 ? upper : f.type === 2 ? lower : Math.sqrt(lower * upper), 20, high);
	const freqEps = (cutoff === 20 || cutoff === high) ? 0 : Math.max(1, cutoff * 0.002);
	smooth(ctx, node.frequency, cutoff, initial, freqEps);
	if (node.Q) {
		const q = f.type === 3 ? clamp(cutoff / Math.max(1, upper - lower), 0.01, 30) : -3;
		if (initial || Math.abs(node.Q.value - q) > 0.005) node.Q.value = q;
	}
}

function disconnect(route) {
	if (route.biquad) route.biquad.disconnect();
	if (route.gain) route.gain.disconnect();
	route.biquad = route.gain = route.applied = null;
}

function maxImpulseSeconds() {
	if (typeof root.__minecraftWebWeakGpu === "function" && root.__minecraftWebWeakGpu()) return 2;
	const nav = root.navigator;
	if (!nav) return 4;
	if (/\bCrOS\b/i.test(String(nav.userAgent || ""))) return 2;
	if (typeof nav.deviceMemory === "number" && nav.deviceMemory > 0 && nav.deviceMemory <= 4) return 2;
	if (typeof nav.hardwareConcurrency === "number" && nav.hardwareConcurrency > 0 && nav.hardwareConcurrency <= 4) return 2;
	return 4;
}

// Synthesize diffuse stereo reflections with separate low, mid and high
// frequency RT60 envelopes. No per-sample allocation or transcendental decay.
function impulse(ctx, p) {
	const rate = ctx.sampleRate;
	const early = Math.round(rate * p.REFLECTIONS_DELAY);
	const late = early + Math.round(rate * p.LATE_REVERB_DELAY);
	const length = Math.min(Math.floor(rate * maxImpulseSeconds()), late + Math.ceil(rate * p.DECAY_TIME));
	const buffer = ctx.createBuffer(2, length, rate);
	const hf = 1 - Math.exp(-2 * Math.PI * p.HFREFERENCE / rate);
	const lf = 1 - Math.exp(-2 * Math.PI * p.LFREFERENCE / rate);
	const decay = Math.log(0.001) / (rate * p.DECAY_TIME);
	const step = Math.exp(decay), stepLF = Math.exp(decay / p.DECAY_LFRATIO);
	const absorption = Math.pow(p.AIR_ABSORPTION_GAINHF, 343 / rate);
	const stepHF = Math.min(p.DECAY_HFLIMIT ? step : 1, Math.exp(decay / p.DECAY_HFRATIO) * absorption);
	const density = 0.025 + 0.975 * p.DENSITY;
	const echo = Math.round(rate * p.ECHO_TIME);
	const period = 2 * Math.PI / (rate * p.MODULATION_TIME);
	const amplitude = p.GAIN * Math.sqrt(6 / (density * rate * p.DECAY_TIME));
	for (let ch = 0; ch < 2; ch++) {
		const data = buffer.getChannelData(ch);
		const side = ch ? 1 : -1;
		const pan = v => Math.sqrt(1 + side * clamp(v[0], -1, 1)) / (1 + 0.25 * Math.hypot(v[1], v[2]));
		const reflections = p.REFLECTIONS_GAIN * p.GAIN * pan(p.REFLECTIONS_PAN);
		const tail = p.LATE_REVERB_GAIN * amplitude * pan(p.LATE_REVERB_PAN);
		if (early < length) data[early] = reflections;
		for (let tap = 1; tap <= 6; tap++) {
			const t = early + Math.round(rate * (0.001 + tap * (0.0017 + ch * 0.00013)) / (0.5 + density));
			if (t < length) data[t] += side * reflections * p.DIFFUSION / (tap + 1);
		}
		let seed = ch ? 0x243f6a88 : 0x13198a2e;
		let low = 0, mid = 0, prev = 0, env = tail, bass = tail * p.GAINLF, treble = tail * p.GAINHF;
		for (let i = late; i < length; i++) {
			seed ^= seed << 13;
			seed ^= seed >>> 17;
			seed ^= seed << 5;
			const white = (seed >>> 0) / 4294967296;
			const noise = white < density ? white * 2 / density - 1 : 0;
			const sample = noise + (1 - p.DIFFUSION) * prev * 0.88;
			prev = sample;
			low += (sample - low) * lf;
			mid += (sample - mid) * hf;
			let v = low * bass + (mid - low) * env + (sample - mid) * treble;
			if (p.MODULATION_DEPTH) v *= 1 + p.MODULATION_DEPTH * Math.sin(period * i + ch);
			if (p.ECHO_DEPTH && i >= early + echo) v += data[i - echo] * p.ECHO_DEPTH * 0.65;
			data[i] += v;
			env *= step;
			bass *= stepLF;
			treble *= stepHF;
		}
	}
	return buffer;
}

function parameterTable(prefix) {
	const table = [];
	for (const key of Object.keys(E)) {
		if (!key.startsWith(prefix)) continue;
		const name = key.slice(prefix.length);
		if (/^(MIN|MAX|DEFAULT)_/.test(name)) continue;
		const pan = name.endsWith("_PAN");
		table[E[key]] = {
			name, pan, float: name !== "DECAY_HFLIMIT",
			min: Math.fround(E[prefix + "MIN_" + name]), max: Math.fround(E[prefix + "MAX_" + name]),
			value: pan ? [0, 0, 0] : E[prefix + "DEFAULT_" + name]
		};
	}
	return table;
}

function createDevice(ctx, implicit) {
	const effects = new Map(), filters = new Map(), slots = new Map(), sources = new Map();
	const names = {Effect: effects, Filter: filters, AuxiliaryEffectSlot: slots, Source: sources};
	const reverbs = {1: parameterTable("AL_REVERB_"), 32768: parameterTable("AL_EAXREVERB_")};
	const defaults = {};
	for (const def of reverbs[E.AL_EFFECT_EAXREVERB]) if (def) defaults[def.name] = def.value;
	// The port uses an implicit context. A restored Library.init opens the same
	// device explicitly, before WebAudio has necessarily received a gesture.
	const deviceId = nextHandle++;
	let contextId = implicit ? nextHandle++ : 0, current = contextId;
	let next = 1, error = 0, alcError = 0, sends = SENDS;
	let model = A.AL_INVERSE_DISTANCE_CLAMPED, perSource = false;
	let lastListenerX = NaN, lastListenerY = NaN, lastListenerZ = NaN;
	function fail(code) { recordError(code); if (!error) error = code; return []; }
	function deviceFail(code) { recordError(code); if (!alcError) alcError = code; return []; }
	const invalid = () => fail(A.AL_INVALID_VALUE);
	const badEnum = () => fail(A.AL_INVALID_ENUM);
	const badName = () => fail(A.AL_INVALID_NAME);

	function validDevice(id) {
		if (id === deviceId) return true;
		deviceFail(C.ALC_INVALID_DEVICE);
		return false;
	}

	function createContext(id, attrs) {
		if (!validDevice(id)) return 0;
		if (contextId && !implicit) { deviceFail(C.ALC_INVALID_VALUE); return 0; }
		let count = SENDS;
		for (let i = 0; attrs && attrs[i] !== 0; i += 2) {
			const key = attrs[i], v = attrs[i + 1];
			// The browser controls the output limiter and sample rate. Treat
			// those and source counts as hints and report the actual values.
			if (!Number.isInteger(v) || v < 0 ||
				![E.ALC_MAX_AUXILIARY_SENDS, ALC_OUTPUT_LIMITER_SOFT, C.ALC_FREQUENCY,
					C.ALC_REFRESH, C.ALC_SYNC, ALC11.ALC_MONO_SOURCES, ALC11.ALC_STEREO_SOURCES].includes(key)) {
				deviceFail(C.ALC_INVALID_VALUE);
				return 0;
			}
			if (key === E.ALC_MAX_AUXILIARY_SENDS) count = Math.min(v, SENDS);
		}
		sends = count;
		implicit = false;
		if (!contextId) contextId = nextHandle++;
		return contextId;
	}

	function attributes() {
		return [C.ALC_FREQUENCY, ctx ? ctx.sampleRate : 48000, ALC11.ALC_MONO_SOURCES, MONO,
			ALC11.ALC_STEREO_SOURCES, STEREO, E.ALC_MAX_AUXILIARY_SENDS, sends, 0];
	}

	function deviceValues(p) {
		switch (p) {
			case E.ALC_MAX_AUXILIARY_SENDS: return [sends];
			case ALC_NUM_HRTF_SPECIFIERS_SOFT: return [0];
			case C.ALC_MAJOR_VERSION: case C.ALC_MINOR_VERSION: case E.ALC_EFX_MAJOR_VERSION: return [1];
			case C.ALC_SYNC: case E.ALC_EFX_MINOR_VERSION: return [0];
			case C.ALC_FREQUENCY: return [ctx ? ctx.sampleRate : 48000];
			case C.ALC_REFRESH: return [60];
			case ALC11.ALC_MONO_SOURCES: return [MONO];
			case ALC11.ALC_STEREO_SOURCES: return [STEREO];
			case C.ALC_ATTRIBUTES_SIZE: return [attributes().length];
			case C.ALC_ALL_ATTRIBUTES: return attributes();
			default: return deviceFail(C.ALC_INVALID_ENUM);
		}
	}

	function destroyBus(slot) {
		if (!slot.bus) return;
		slot.bus.disconnect();
		slot.wet.disconnect();
		slot.bus = slot.wet = null;
	}

	function applySlot(slot) {
		if (!ctx || !ctx.createConvolver) return;
		const effect = effects.get(slot.effect);
		if (!slot.bus) {
			if (!effect && !slot.referenced) return;
			slot.bus = ctx.createConvolver();
			slot.bus.normalize = false;
			slot.wet = ctx.createGain();
			slot.bus.connect(slot.wet);
			slot.wet.connect(ctx.destination);
			smooth(ctx, slot.wet.gain, slot.gain, true);
		}
		let ir = null;
		if (effect && effect.type) {
			if (!effect.ir) effect.ir = impulse(ctx, effect.params);
			ir = effect.ir;
		}
		if (slot.bus.buffer !== ir) {
			slot.bus.buffer = ir;
			refreshSlot(slot);
		}
	}

	// Explicit slot apply is synchronous. Batch edits to a bound effect until
	// the end of this turn and reuse one buffer across slots using that effect.
	function dirty(effect) {
		effect.ir = null;
		if (!ctx || effect.queued) return;
		effect.queued = true;
		Promise.resolve().then(() => {
			effect.queued = false;
			if (!effects.has(effect.id)) return;
			for (const slot of slots.values()) if (slot.effect === effect.id) applySlot(slot);
		});
	}

	// The panner already supplies vanilla distance attenuation. Additional
	// OpenAL absorption and room rolloff start beyond the reference distance.
	function tuneRoute(s, r, initial) {
		const slot = slots.get(r.slot), v = s.values;
		let hf = 1, amount = 1;
		if (!s.relative && ctx.listener && ctx.listener.positionX) {
			const listener = ctx.listener, pos = v[A.AL_POSITION];
			const distance = Math.hypot(pos[0] - listener.positionX.value, pos[1] - listener.positionY.value,
				pos[2] - listener.positionZ.value);
			const ref = Math.max(0.001, s.panner ? s.panner.refDistance || 1 : v[A.AL_REFERENCE_DISTANCE]);
			const excess = Math.max(0, distance - ref);
			if (v[slot ? E.AL_AUXILIARY_SEND_FILTER_GAINHF_AUTO : E.AL_DIRECT_FILTER_GAINHF_AUTO])
				hf = Math.pow(0.994, excess * v[E.AL_AIR_ABSORPTION_FACTOR]);
			if (slot && slot.auto && v[E.AL_AUXILIARY_SEND_FILTER_GAIN_AUTO]) {
				const effect = effects.get(slot.effect);
				const rolloff = v[E.AL_ROOM_ROLLOFF_FACTOR] + (effect && effect.type ? effect.params.ROOM_ROLLOFF_FACTOR : 0);
				amount = ref / (ref + rolloff * excess);
			}
		}
		if (initial || r.amount !== amount || r.hf !== hf || r.applied !== r.filter) {
			tune(ctx, r, initial, amount, hf);
			r.amount = amount;
			r.hf = hf;
			r.applied = r.filter;
		}
	}

	function retune(s) {
		if (s.direct.gain) tuneRoute(s, s.direct, false);
		for (const r of s.sends) if (r.gain) tuneRoute(s, r, false);
	}

	function refreshSlot(slot) {
		for (const s of sources.values()) {
			for (const r of s.sends) if (r.slot === slot.id && r.gain) tuneRoute(s, r, false);
		}
	}

	function route() { return {filterId: 0, filter: null, slot: 0, gain: null, biquad: null}; }
	function bindRoute(s, r, id, slotId) {
		const filter = filters.get(id);
		const type = filter ? filter.type : 0;
		const nextFilter = type ? {type, gain: filter.values[1],
			lf: type === 1 ? 1 : filter.values[2],
			hf: type === 2 ? 1 : filter.values[type === 3 ? 3 : 2]} : null;
		const isDirect = r === s.direct;
		const hadFilter = !!r.filter;
		const hasFilter = !!nextFilter;
		r.filterId = id;
		r.filter = nextFilter;
		if (isDirect) {
			r.slot = 0;
			if (!hadFilter && !hasFilter) return;
			if (r.gain && hadFilter === hasFilter) {
				tuneRoute(s, r, false);
				return;
			}
			disconnect(r);
			rewire(s);
			return;
		}
		const slot = slots.get(slotId);
		const active = !!(slot && (!nextFilter || nextFilter.gain > 0.001));
		if (r.gain && r.slot === slotId && !!r.biquad === hasFilter && slot) {
			tuneRoute(s, r, false);
			return;
		}
		r.slot = slotId;
		if (!r.gain) {
			if (!active || !s.gain || !ctx) return;
			if (!slot.bus) { slot.referenced = true; applySlot(slot); }
			if (!slot.bus) return;
			const wantTap = s.panner && !s.relative ? s.panner : s.gain;
			if (s.wired && s.tap === wantTap) {
				wire(s, s.tap, r, slot.bus);
				return;
			}
			rewire(s);
			return;
		}
		disconnect(r);
		rewire(s);
	}

	function wire(s, input, r, output) {
		if (!r.gain) {
			r.gain = ctx.createGain();
			if (r.filter) {
				r.biquad = ctx.createBiquadFilter();
				r.biquad.connect(r.gain);
			}
			tuneRoute(s, r, true);
			r.gain.connect(output);
		} else tuneRoute(s, r, false);
		input.connect(r.biquad || r.gain);
	}

	// The dry path and all sends tap the last vanilla node. Relative sounds
	// bypass the panner. Neither input can bypass the channel's volume control.
	function rewire(s) {
		if (!s.gain || !ctx) return;
		const wantPanner = !!(s.panner && !s.relative);
		const input = wantPanner ? s.panner : s.gain;
		if (wantPanner) {
			if (!s.gainToPanner) {
				s.gain.disconnect();
				s.gain.connect(s.panner);
				s.gainToPanner = true;
			}
			s.panner.disconnect();
		} else {
			s.gain.disconnect();
			s.gainToPanner = false;
			if (s.panner && s.tap === s.panner) s.panner.disconnect();
		}
		if (s.direct.filter) wire(s, input, s.direct, ctx.destination);
		else input.connect(ctx.destination);
		for (const r of s.sends) {
			const slot = slots.get(r.slot);
			if (!slot || (!r.gain && r.filter && r.filter.gain <= 0.001)) continue;
			if (!slot.bus) { slot.referenced = true; applySlot(slot); }
			if (slot.bus) wire(s, input, r, slot.bus);
		}
		s.wired = true;
		s.tap = input;
	}

	function clearRoutes(s, keepBindings = false) {
		for (const r of [s.direct, ...s.sends]) {
			disconnect(r);
			if (keepBindings) continue;
			r.filter = null;
			r.filterId = r.slot = 0;
		}
		if (s.gain) s.gain.disconnect();
		if (s.panner) s.panner.disconnect();
		s.wired = false;
		s.tap = null;
		s.gainToPanner = false;
	}

	function makeSource(id, gain, panner, control) {
		const s = {id, gain, panner, control, relative: 0, state: A.AL_INITIAL, direct: route(),
			wired: !!gain, tap: gain ? (panner || gain) : null, gainToPanner: !!(gain && panner),
			model: panner ? AL11.AL_LINEAR_DISTANCE : A.AL_INVERSE_DISTANCE_CLAMPED,
			sends: Array.from({length: SENDS}, route), lastSend: 0, values: {
				[A.AL_POSITION]: [0, 0, 0], [A.AL_DIRECTION]: [0, 0, 0], [A.AL_VELOCITY]: [0, 0, 0],
				[A.AL_GAIN]: 1, [A.AL_PITCH]: 1, [A.AL_LOOPING]: 0,
				[A.AL_REFERENCE_DISTANCE]: 1, [A.AL_MAX_DISTANCE]: 3.4028235e38, [A.AL_ROLLOFF_FACTOR]: 1,
				[E.AL_AIR_ABSORPTION_FACTOR]: 0, [E.AL_ROOM_ROLLOFF_FACTOR]: 0, [E.AL_CONE_OUTER_GAINHF]: 1,
				[E.AL_DIRECT_FILTER_GAINHF_AUTO]: 1, [E.AL_AUXILIARY_SEND_FILTER_GAIN_AUTO]: 1,
				[E.AL_AUXILIARY_SEND_FILTER_GAINHF_AUTO]: 1
			}};
		sources.set(id, s);
		return s;
	}

	function standalone(s) {
		if (!ctx || !ctx.createGain) return;
		s.gain = ctx.createGain();
		if (ctx.createPanner) s.panner = ctx.createPanner();
		s.gain.gain.value = s.values[A.AL_GAIN];
		for (const p of [A.AL_POSITION, A.AL_DIRECTION, A.AL_REFERENCE_DISTANCE, A.AL_ROLLOFF_FACTOR, A.AL_MAX_DISTANCE])
			updatePanner(s, p, s.values[p]);
		applyDistance(s);
		rewire(s);
	}

	function gen(kind) {
		const id = next++;
		switch (kind) {
			case "Effect": effects.set(id, {id, type: 0, params: null, ir: null}); break;
			case "Filter": filters.set(id, {id, type: 0, values: [0, 1, 1, 1]}); break;
			case SLOT: slots.set(id, {id, effect: 0, gain: 1, auto: 1, bus: null}); break;
			case "Source": standalone(makeSource(id, null, null, null)); break;
		}
		return id;
	}

	function remove(kind, ids) {
		if (!ids) return invalid();
		const map = names[kind];
		for (const id of ids) if (!map.has(id)) return badName();
		for (const id of ids) {
			const obj = map.get(id);
			if (!map.delete(id)) continue;
			if (kind === "Source") {
				clearRoutes(obj);
				if (obj.control) obj.control(A.AL_STOPPED, 0);
			} else if (kind === "Effect") {
				for (const slot of slots.values()) if (slot.effect === id) {
					slot.effect = 0;
					applySlot(slot);
				}
			} else {
				if (kind === SLOT) destroyBus(obj);
				for (const s of sources.values()) {
					if (kind === "Filter" && s.direct.filterId === id) bindRoute(s, s.direct, 0, 0);
					for (const r of s.sends) {
						if (kind === SLOT && r.slot === id) bindRoute(s, r, 0, 0);
						if (kind === "Filter" && r.filterId === id) bindRoute(s, r, 0, r.slot);
					}
				}
			}
		}
	}


	const vectors = [A.AL_POSITION, A.AL_DIRECTION, A.AL_VELOCITY];
	const switches = [A.AL_LOOPING, E.AL_DIRECT_FILTER_GAINHF_AUTO,
		E.AL_AUXILIARY_SEND_FILTER_GAIN_AUTO, E.AL_AUXILIARY_SEND_FILTER_GAINHF_AUTO];
	const distances = {[A.AL_MAX_DISTANCE]: "maxDistance", [A.AL_REFERENCE_DISTANCE]: "refDistance",
		[A.AL_ROLLOFF_FACTOR]: "rolloffFactor"};

	function validModel(v) {
		return v === A.AL_NONE || (v >= A.AL_INVERSE_DISTANCE && v <= AL11.AL_EXPONENT_DISTANCE_CLAMPED);
	}

	function applyDistance(s) {
		if (!s.panner) return;
		const v = perSource ? s.model : model;
		if (v !== A.AL_NONE) s.panner.distanceModel = v >= AL11.AL_EXPONENT_DISTANCE ? "exponential" :
			v >= AL11.AL_LINEAR_DISTANCE ? "linear" : "inverse";
		s.panner.rolloffFactor = v === A.AL_NONE ? 0 : s.values[A.AL_ROLLOFF_FACTOR];
	}

	function updatePanner(s, p, v) {
		const node = s.panner;
		if (!node) return;
		if (p === A.AL_ROLLOFF_FACTOR && (perSource ? s.model : model) === A.AL_NONE) return;
		if (distances[p]) node[distances[p]] = v;
		if (p !== A.AL_POSITION && p !== A.AL_DIRECTION) return;
		const axis = p === A.AL_POSITION ? "position" : "orientation";
		if (node[axis + "X"]) {
			node[axis + "X"].value = v[0];
			node[axis + "Y"].value = v[1];
			node[axis + "Z"].value = v[2];
		} else if (p === A.AL_POSITION && node.setPosition) node.setPosition(...v);
		else if (p === A.AL_DIRECTION && node.setOrientation) node.setOrientation(...v);
	}

	function setSource(s, p, float, values, vector) {
		const x = values[0];
		if (p === A.AL_DISTANCE_MODEL && !float) {
			if (!validModel(x)) return invalid();
			s.model = x;
			if (perSource) applyDistance(s);
			return;
		}
		if (p === E.AL_DIRECT_FILTER && !float) {
			if (x && !filters.has(x)) return badName();
			return bindRoute(s, s.direct, x, 0);
		}
		if (p === E.AL_AUXILIARY_SEND_FILTER && !float) {
			// The scalar form addresses send zero. Vector forms use (slot, index, filter).
			if (vector && values.length < 3) return invalid();
			const index = vector ? values[1] : 0, filter = vector ? values[2] : 0;
			if (!Number.isInteger(index) || !Number.isInteger(filter) || index < 0 || index >= sends) return invalid();
			if ((x && !slots.has(x)) || (filter && !filters.has(filter))) return badName();
			s.lastSend = index;
			return bindRoute(s, s.sends[index], filter, x);
		}
		if (vectors.includes(p)) {
			if (!vector || values.length < 3 || !Number.isFinite(values[1]) || !Number.isFinite(values[2])) return invalid();
			const pos = [x, values[1], values[2]];
			s.values[p] = pos;
			updatePanner(s, p, pos);
			if (p === A.AL_POSITION) retune(s);
			return;
		}
		if (p === A.AL_SOURCE_RELATIVE || switches.includes(p)) {
			if (float) return badEnum();
			if (x !== 0 && x !== 1) return invalid();
			if (p === A.AL_SOURCE_RELATIVE) {
				if (s.relative !== x) { s.relative = x; rewire(s); }
			} else s.values[p] = x;
		} else {
			if (!float || !(p in s.values)) return badEnum();
			if (x < 0 || (p === A.AL_PITCH && !x) || (p === A.AL_MAX_DISTANCE && !x) ||
				(p === E.AL_CONE_OUTER_GAINHF && x > 1) ||
				((p === E.AL_AIR_ABSORPTION_FACTOR || p === E.AL_ROOM_ROLLOFF_FACTOR) && x > 10)) return invalid();
			s.values[p] = x;
			if (p === A.AL_GAIN && s.gain) s.gain.gain.value = x;
			updatePanner(s, p, x);
		}
		if (p === A.AL_REFERENCE_DISTANCE || p >= E.AL_AIR_ABSORPTION_FACTOR) retune(s);
		if (s.control && (p === A.AL_PITCH || p === A.AL_LOOPING || p === A.AL_GAIN || p === A.AL_SOURCE_RELATIVE))
			s.control(p, x);
	}

	function sourceValue(s, p, float, vector) {
		if (!float) {
			if (p === A.AL_DISTANCE_MODEL) return [s.model];
			if (p === A.AL_SOURCE_RELATIVE) return [s.relative];
			if (p === A.AL_SOURCE_STATE) return [s.state];
			if (p === E.AL_DIRECT_FILTER) return [s.direct.filterId];
			if (p === E.AL_AUXILIARY_SEND_FILTER) {
				const r = s.sends[s.lastSend];
				return vector ? [r.slot, s.lastSend, r.filterId] : [r.slot];
			}
		}
		if (!(p in s.values)) return badEnum();
		if (vectors.includes(p)) {
			if (!vector) return badEnum();
			const node = s.panner;
			let v = s.values[p];
			if (p === A.AL_POSITION && node && node.positionX)
				v = [node.positionX.value, node.positionY.value, node.positionZ.value];
			return float ? v : v.map(Math.trunc);
		}
		if (float === switches.includes(p)) return badEnum();
		if (p === A.AL_GAIN && s.gain) return [s.gain.gain.value];
		if (distances[p] && s.panner && s.panner[distances[p]] != null) return [s.panner[distances[p]]];
		return [s.values[p]];
	}

	function set(kind, id, p, float, values, vector) {
		const o = names[kind].get(id);
		if (!o) return badName();
		if (!values || !values.length || !Number.isFinite(values[0])) return invalid();
		const x = values[0];
		if (!float && !Number.isInteger(x)) return invalid();
		if (kind === "Source") return setSource(o, p, float, values, vector);
		if (kind === SLOT) {
			if (p === E.AL_EFFECTSLOT_EFFECT && !float) {
				if (x && !effects.has(x)) return badName();
				o.effect = x;
				applySlot(o);
			} else if (p === E.AL_EFFECTSLOT_GAIN && float) {
				if (x < 0 || x > 1) return invalid();
				o.gain = x;
				if (o.wet) smooth(ctx, o.wet.gain, x, false, x === 1 ? 0 : 0.001);
			} else if (p === E.AL_EFFECTSLOT_AUXILIARY_SEND_AUTO && !float) {
				if (x !== 0 && x !== 1) return invalid();
				o.auto = x;
				refreshSlot(o);
			} else return badEnum();
			return;
		}
		if (kind === "Filter") {
			if (p === E.AL_FILTER_TYPE && !float) {
				if (x < 0 || x > E.AL_FILTER_BANDPASS) return invalid();
				if (o.type !== x) { o.type = x; o.values.fill(1); }
			} else {
				if (!float || !o.type || p < 1 || p > (o.type === 3 ? 3 : 2)) return badEnum();
				if (x < 0 || x > 1) return invalid();
				o.values[p] = x;
			}
			return;
		}
		if (p === E.AL_EFFECT_TYPE && !float) {
			if (x && !reverbs[x]) return invalid();
			if (o.type === x) return;
			o.type = x;
			o.params = {...defaults};
		} else {
			const def = o.type && reverbs[o.type][p];
			if (!def || float !== def.float) return badEnum();
			if (def.pan) {
				if (!vector || values.length < 3 || !Number.isFinite(values[1]) || !Number.isFinite(values[2])) return invalid();
				const prev = o.params[def.name];
				if (prev[0] === x && prev[1] === values[1] && prev[2] === values[2]) return;
				o.params[def.name] = [x, values[1], values[2]];
			} else {
				if (Math.fround(x) < def.min || Math.fround(x) > def.max) return invalid();
				if (o.params[def.name] === x) return;
				o.params[def.name] = x;
			}
		}
		dirty(o);
	}

	function value(kind, id, p, float, vector) {
		if (kind === "Device") return deviceValues(p);
		const o = names[kind].get(id);
		if (!o) return badName();
		if (kind === "Source") return sourceValue(o, p, float, vector);
		if (kind === SLOT) {
			if (p === E.AL_EFFECTSLOT_EFFECT && !float) return [o.effect];
			if (p === E.AL_EFFECTSLOT_GAIN && float) return [o.gain];
			if (p === E.AL_EFFECTSLOT_AUXILIARY_SEND_AUTO && !float) return [o.auto];
			return badEnum();
		}
		if (kind === "Filter") {
			if (p === E.AL_FILTER_TYPE && !float) return [o.type];
			if (!float || !o.type || p < 1 || p > (o.type === 3 ? 3 : 2)) return badEnum();
			return [o.values[p]];
		}
		if (p === E.AL_EFFECT_TYPE && !float) return [o.type];
		const def = o.type && reverbs[o.type][p];
		if (!def || def.float !== float || (def.pan && !vector)) return badEnum();
		return def.pan ? o.params[def.name] : [o.params[def.name]];
	}

	function state(id, nextState, fromChannel) {
		const s = sources.get(id);
		if (!s) { if (!fromChannel) badName(); return; }
		const old = s.state;
		s.state = nextState;
		if (nextState === A.AL_STOPPED) clearRoutes(s);
		else if (nextState === A.AL_PLAYING && old === A.AL_STOPPED) rewire(s);
		if (!fromChannel && s.control) s.control(nextState, 0);
	}

	return {
		gen, set, remove, invalid, state, deviceId, validDevice, createContext,
		is: (kind, id) => names[kind].has(id),
		read(kind, id, p, float, count, vector) {
			const result = value(kind, id, p, float, vector);
			if (count < result.length) return kind === "Device" ? deviceFail(C.ALC_INVALID_VALUE) : invalid();
			return result;
		},
		error() { const e = error; error = 0; return e; },
		deviceError() { const e = alcError; alcError = 0; return e; },
		current: () => current,
		makeCurrent(id) {
			if (id !== 0 && id !== contextId) { deviceFail(C.ALC_INVALID_CONTEXT); return false; }
			current = id;
			return true;
		},
		device(id) {
			if (id && id === contextId) return deviceId;
			deviceFail(C.ALC_INVALID_CONTEXT);
			return 0;
		},
		destroyContext(id) {
			if (!this.device(id)) return;
			// Tell any live Channel to stop and release its registered ID
			// before tearing down its routes. WebAudio keeps the AudioContext.
			remove("Source", Array.from(sources.keys()));
			this.dispose();
			current = contextId = error = 0;
			sends = SENDS;
			model = A.AL_INVERSE_DISTANCE_CLAMPED;
			perSource = false;
		},
		closeDevice(id) {
			if (!validDevice(id)) return false;
			if (contextId) { deviceFail(C.ALC_INVALID_DEVICE); return false; }
			root.WebcraftOpenAL.close(false);
			return true;
		},
		distanceModel(v) {
			if (!validModel(v)) return badEnum();
			model = v;
			if (!perSource) for (const s of sources.values()) applyDistance(s);
		},
		enable(p, enabled) {
			if (p !== AL_SOURCE_DISTANCE_MODEL) return badEnum();
			perSource = enabled;
			for (const s of sources.values()) applyDistance(s);
		},
		alInteger(p, capabilityOnly = false) {
			if (!capabilityOnly && p === A.AL_DISTANCE_MODEL) return model;
			if (p === AL_SOURCE_DISTANCE_MODEL) return +perSource;
			badEnum();
			return 0;
		},
		alExtension: name => typeof name === "string" && alExtensions.has(name.toLowerCase()),
		extension: name => typeof name === "string" && /^(ALC_EXT_EFX|ALC_EXT_thread_local_context)$/i.test(name),
		integer: p => deviceValues(p)[0] || 0,
		deviceString(p) {
			if (p === C.ALC_EXTENSIONS) return "ALC_EXT_EFX ALC_EXT_thread_local_context";
			if ([C.ALC_DEVICE_SPECIFIER, C.ALC_DEFAULT_DEVICE_SPECIFIER, ALC11.ALC_ALL_DEVICES_SPECIFIER,
				ALC11.ALC_DEFAULT_ALL_DEVICES_SPECIFIER].includes(p)) return "WebAudio";
			deviceFail(C.ALC_INVALID_ENUM);
			return null;
		},
		string(p) {
			if (p === A.AL_VERSION) return "1.1 Webcraft";
			if (p === A.AL_VENDOR) return "Webcraft";
			if (p === A.AL_RENDERER) return "WebAudio";
			if (p === A.AL_EXTENSIONS) return AL_EXTENSIONS;
			if (p >= A.AL_INVALID_NAME && p <= A.AL_OUT_OF_MEMORY)
				return ["Invalid name", "Invalid enum", "Invalid value", "Invalid operation", "Out of memory"][p - A.AL_INVALID_NAME];
			badEnum();
			return null;
		},
		setContext(context) {
			if (!context || context === ctx) return;
			for (const s of sources.values()) {
				// Preserve logical filter/send bindings, never nodes from the old graph.
				if (s.control && s.gain && s.gain.context === context) continue;
				clearRoutes(s, true);
				s.gain = s.panner = null;
			}
			ctx = context;
			lastListenerX = lastListenerY = lastListenerZ = NaN;
			for (const e of effects.values()) e.ir = null;
			for (const slot of slots.values()) { destroyBus(slot); applySlot(slot); }
			for (const s of sources.values()) if (!s.control) standalone(s);
		},
		listenerMoved() {
			if (ctx && ctx.listener && ctx.listener.positionX) {
				const lx = ctx.listener.positionX.value;
				const ly = ctx.listener.positionY.value;
				const lz = ctx.listener.positionZ.value;
				if (Math.abs(lx - lastListenerX) < 0.01 && Math.abs(ly - lastListenerY) < 0.01 && Math.abs(lz - lastListenerZ) < 0.01) return;
				lastListenerX = lx;
				lastListenerY = ly;
				lastListenerZ = lz;
			}
			for (const s of sources.values()) retune(s);
		},
		dispose() {
			lastListenerX = lastListenerY = lastListenerZ = NaN;
			for (const s of sources.values()) clearRoutes(s);
			for (const slot of slots.values()) destroyBus(slot);
			for (const map of Object.values(names)) map.clear();
		},
		register(gain, panner, control) { return makeSource(next++, gain, panner, control).id; },
		release(id) {
			const s = sources.get(id);
			if (s) { clearRoutes(s); sources.delete(id); }
		},
		channel(id, event, x, y, z) {
			const s = sources.get(id);
			if (!s) return;
			if (event === A.AL_SOURCE_RELATIVE) {
				if (s.relative !== x) { s.relative = x; rewire(s); }
			} else if (event === A.AL_POSITION) {
				s.values[event] = [x, y, z];
				retune(s);
			} else if (event === A.AL_MAX_DISTANCE) {
				s.values[event] = x;
			} else if (event === A.AL_LOOPING || event === A.AL_PITCH) {
				s.values[event] = x;
				return;
			} else state(id, event, true);
			if (root.EaglerJvmBridge && root.EaglerJvmBridge.dispatchAudioChannel)
				root.EaglerJvmBridge.dispatchAudioChannel(s, event, x, y, z);
		}
	};
}

return {constants: {AL10, AL11, ALC10, ALC11, EXTEfx}, createDevice};
}

let backend, allowImplicitContext = true;
function load() { return backend || (backend = loadBackend()); }

// No audio nodes, source records or impulse buffers until an AL consumer is present.
root.WebcraftOpenAL = {
	get constants() { return load().constants; },
	get totalErrors() { return totalErrors; },
	get lastError() { return lastError; },
	active: null,
	context: null,
	get() { return this.active || (this.active = load().createDevice(this.context, allowImplicitContext)); },
	current() { return this.active || allowImplicitContext ? this.get().current() : 0; },
	openDevice(name) {
		if (name && name !== "WebAudio") return 0;
		allowImplicitContext = false;
		return this.get().deviceId;
	},
	setContext(ctx) {
		this.context = ctx;
		if (this.active) this.active.setContext(ctx);
	},
	// Library.cleanup resets the port. An explicit alcCloseDevice leaves no
	// current context until the caller opens and binds another one.
	close(reset = true) {
		if (this.active) this.active.dispose();
		this.active = null;
		allowImplicitContext = reset;
	}
};
})(globalThis);
