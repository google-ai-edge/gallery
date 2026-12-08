/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.ai.edge.gallery.customtasks.photocheck

import com.google.ai.edge.gallery.R

/**
 * Built-in requirement packs, bundled test photos, and 1-tap custom rule ideas aligned with the
 * MediaPipe `id_photo` vision decision sample (`PASSPORT_RULES`).
 */
object PhotoCheckRulePacks {
  const val SAMPLE_COMPLIANT_1 = "compliant_1"
  const val SAMPLE_COMPLIANT_2 = "compliant_2"
  const val SAMPLE_SUNGLASSES = "sunglasses"
  const val SAMPLE_EYES_CLOSED = "eyes_closed"
  const val SAMPLE_TOO_CLOSE = "too_close"
  const val SAMPLE_TOO_FAR = "too_far"
  const val SAMPLE_TILTED_SELFIE = "tilted_selfie"
  const val SAMPLE_MASK_CAP = "mask_cap"

  // Compatibility aliases for tests referencing previous constant names.
  const val SAMPLE_STUDIO_ID = SAMPLE_COMPLIANT_1
  const val SAMPLE_DIM_ANGLED = SAMPLE_TILTED_SELFIE
  const val SAMPLE_GROUP_SELFIE = SAMPLE_SUNGLASSES
  const val SAMPLE_RECEIPT = SAMPLE_TOO_CLOSE
  const val SAMPLE_PRODUCT = SAMPLE_TOO_FAR

  const val PACK_PASSPORT_ID = "passport_id"
  const val PACK_BADGE_PROFILE = "badge_profile"
  const val PACK_CUSTOM = "custom_pack"
  const val PACK_RECEIPT_DOC = "receipt_doc"
  const val PACK_PRODUCT_LISTING = PACK_BADGE_PROFILE
  const val PACK_GROUP_SELFIE = "group_selfie"

  /**
   * Bundled sample test images from the MediaPipe `id_photo` sample packaged under
   * `assets/photocheck/`.
   */
  fun allSamples(): List<PhotoSampleItem> =
    listOf(
      PhotoSampleItem(
        id = SAMPLE_COMPLIANT_1,
        label = "Compliant #1",
        assetPath = "photocheck/passport_compliant_female.jpg",
        subtitle = "Front-facing studio portrait on plain white background (passes 6/6)",
        labelResId = R.string.photocheck_sample_compliant_1_label,
        subtitleResId = R.string.photocheck_sample_compliant_1_subtitle,
      ),
      PhotoSampleItem(
        id = SAMPLE_COMPLIANT_2,
        label = "Compliant #2",
        assetPath = "photocheck/passport_compliant_male.jpg",
        subtitle = "Front-facing studio portrait on plain light background (passes 6/6)",
        labelResId = R.string.photocheck_sample_compliant_2_label,
        subtitleResId = R.string.photocheck_sample_compliant_2_subtitle,
      ),
      PhotoSampleItem(
        id = SAMPLE_SUNGLASSES,
        label = "Sunglasses",
        assetPath = "photocheck/id_fail_glasses_smile.jpg",
        subtitle = "Dark tinted sunglasses and open-mouth smile",
        labelResId = R.string.photocheck_sample_sunglasses_label,
        subtitleResId = R.string.photocheck_sample_sunglasses_subtitle,
      ),
      PhotoSampleItem(
        id = SAMPLE_EYES_CLOSED,
        label = "Eyes Closed",
        assetPath = "photocheck/id_fail_eyes_closed_hair.jpg",
        subtitle = "Eyes closed mid-blink with hair bangs across eyes",
        labelResId = R.string.photocheck_sample_eyes_closed_label,
        subtitleResId = R.string.photocheck_sample_eyes_closed_subtitle,
      ),
      PhotoSampleItem(
        id = SAMPLE_TOO_CLOSE,
        label = "Too Close",
        assetPath = "photocheck/id_fail_extreme_zoom_cropped.jpg",
        subtitle = "Extreme macro close-up cropping the top of the head and chin",
        labelResId = R.string.photocheck_sample_too_close_label,
        subtitleResId = R.string.photocheck_sample_too_close_subtitle,
      ),
      PhotoSampleItem(
        id = SAMPLE_TOO_FAR,
        label = "Too Far",
        assetPath = "photocheck/id_fail_distant_waist_up.jpg",
        subtitle = "Distant waist-up outdoor street shot where subject is too far",
        labelResId = R.string.photocheck_sample_too_far_label,
        subtitleResId = R.string.photocheck_sample_too_far_subtitle,
      ),
      PhotoSampleItem(
        id = SAMPLE_TILTED_SELFIE,
        label = "Tilted Selfie",
        assetPath = "photocheck/id_fail_tilted_glasses_selfie.jpg",
        subtitle = "Tilted eyeglasses selfie with indoor room background",
        labelResId = R.string.photocheck_sample_tilted_selfie_label,
        subtitleResId = R.string.photocheck_sample_tilted_selfie_subtitle,
      ),
      PhotoSampleItem(
        id = SAMPLE_MASK_CAP,
        label = "Mask & Cap",
        assetPath = "photocheck/id_fail_mask_hat.jpg",
        subtitle = "Outdoor portrait wearing a cap and face mask",
        labelResId = R.string.photocheck_sample_mask_cap_label,
        subtitleResId = R.string.photocheck_sample_mask_cap_subtitle,
      ),
    )

  /** 1-tap plain-English custom rules using empirically validated visual prototype anchors. */
  fun quickIdeas(): List<QuickRequirementIdea> =
    listOf(
      QuickRequirementIdea(
        label = "No Eyeglasses",
        statement = "Is the person's face natural and bare around the eyes?",
        positiveAnchor =
          "Headshot, selfie, or portrait of a person's natural face, bare open eyes, eyebrows, and skin.",
        negativeAnchor =
          "Thick plastic or wire eyeglass rims, optical spectacle lenses, or tinted sunglasses covering the eyes.",
        labelResId = R.string.photocheck_idea_no_eyeglasses_label,
      ),
      QuickRequirementIdea(
        label = "Plain Neutral Background",
        statement = "Is the background a plain, simple wall or backdrop?",
        positiveAnchor =
          "Indoor portrait or selfie against a wall, room backdrop, or solid studio background.",
        negativeAnchor =
          "Outdoor street scene with trees and buildings, or cluttered indoor room with bookshelves.",
        labelResId = R.string.photocheck_idea_neutral_bg_label,
      ),
      QuickRequirementIdea(
        label = "Neutral Expression",
        statement = "Is the person's facial expression natural with mouth closed?",
        positiveAnchor =
          "Portrait or selfie of a person with a natural relaxed face and closed mouth.",
        negativeAnchor = "Exaggerated wide toothy grin or open-mouth laugh showing teeth.",
        labelResId = R.string.photocheck_idea_neutral_expression_label,
      ),
      QuickRequirementIdea(
        label = "Uncovered Face & Head",
        statement = "Is the lower face uncovered (no mask or cap)?",
        positiveAnchor =
          "Person with visible nose, mouth, lips, and chin, and bare hair with no cap or mask.",
        negativeAnchor =
          "Face hidden behind a protective face mask covering nose and mouth and wearing a cap.",
        labelResId = R.string.photocheck_idea_uncovered_face_label,
      ),
    )

  /** Curated rule packs backed by the empirically validated MediaPipe `PASSPORT_RULES` schema. */
  fun allPacks(): List<PhotoRulePack> =
    listOf(passportIdPack(), badgeProfilePack(), customStarterPack())

  private fun ruleFullFace(): PhotoRequirementRule =
    PhotoRequirementRule(
      id = "full_face",
      label = "Head Inside Frame",
      statement = "Can you see the top of the person's hair and their shirt below the chin?",
      positiveAnchor =
        "Portrait showing the top of the head with hair, the chin, and the shirt or shoulders.",
      negativeAnchor =
        "Tightly cropped macro close-up of only skin, eyes, nose, and lips filling the entire image.",
      normalizePrior = false,
      labelResId = R.string.photocheck_rule_full_face_label,
      options =
        listOf(
          PhotoRuleOption(
            key = "pass_frontal",
            description =
              "Portrait showing the top of the head with hair, the chin, and the shirt or shoulders.",
            displayReason = "Full head & chin in frame",
          ),
          PhotoRuleOption(
            key = "fail_cropped",
            description =
              "Tightly cropped macro close-up of only skin, eyes, nose, and lips filling the entire image.",
            displayReason = "Head/chin clipped at edge",
          ),
        ),
    )

  private fun ruleEyesOpen(): PhotoRequirementRule =
    PhotoRequirementRule(
      id = "eyes_open",
      label = "Eyes Open & Direct",
      statement = "Eye gaze and openness",
      positiveAnchor =
        "Headshot, selfie, or portrait of a person's face with open eyes looking at the camera in indoor or outdoor lighting.",
      negativeAnchor =
        "Person tilting head back staring up at the ceiling or turning head to look far away to the side, sleeping with eyes closed shut, or wearing dark tinted sunglasses.",
      normalizePrior = false,
      labelResId = R.string.photocheck_rule_eyes_open_label,
      options =
        listOf(
          PhotoRuleOption(
            key = "pass_open",
            description =
              "Headshot, selfie, or portrait of a person's face with open eyes looking at the camera in indoor or outdoor lighting.",
            displayReason = "Open & looking at camera",
          ),
          PhotoRuleOption(
            key = "fail_looking_away",
            description =
              "Person tilting head back staring up at the ceiling or turning head to look far away to the side.",
            displayReason = "Not looking straight at camera",
          ),
          PhotoRuleOption(
            key = "fail_closed",
            description =
              "Person with both eyes closed shut, sleeping or blinking with eyelids closed.",
            displayReason = "Eyes closed / blinking",
          ),
          PhotoRuleOption(
            key = "fail_sunglasses",
            description = "Tinted sunglasses shades with opaque lenses hiding the eyes.",
            displayReason = "Hidden behind dark lenses",
          ),
        ),
    )

  private fun ruleNeutralBackground(): PhotoRequirementRule =
    PhotoRequirementRule(
      id = "neutral_background",
      label = "Plain Neutral Background",
      statement = "Is the background a plain, simple wall or backdrop?",
      positiveAnchor =
        "Indoor portrait or selfie against a wall, room backdrop, or solid studio background.",
      negativeAnchor =
        "Outdoor street scene with trees and buildings, or cluttered room background with bookshelves.",
      normalizePrior = false,
      labelResId = R.string.photocheck_rule_neutral_bg_label,
      options =
        listOf(
          PhotoRuleOption(
            key = "pass_white_bg",
            description =
              "Indoor portrait or selfie against a wall, room backdrop, or solid studio background.",
            displayReason = "Plain wall / backdrop",
          ),
          PhotoRuleOption(
            key = "fail_outdoor_street",
            description =
              "Outdoor street scene with green trees, autumn leaves, buildings, and sky in the background.",
            displayReason = "Outdoor street background",
          ),
          PhotoRuleOption(
            key = "fail_indoor_clutter",
            description =
              "Cluttered room background filled with bookshelves, books, and household items.",
            displayReason = "Cluttered room background",
          ),
        ),
    )

  private fun ruleShouldersVisible(): PhotoRequirementRule =
    PhotoRequirementRule(
      id = "shoulders_visible",
      label = "Straight Frontal Pose",
      statement = "Is the person facing straight at the camera with an upright head?",
      positiveAnchor =
        "Upright frontal portrait or headshot of a person facing forward with head straight and neck, t-shirt, shirt collar, or shoulders visible.",
      negativeAnchor =
        "Crooked head tilted diagonally sideways toward one shoulder at a steep angle, steep low-angle view looking up into the nostrils with the head tilted back toward the ceiling, side-turned head in profile looking away from the camera, or camera pointed too high at an empty wall above with the head cropped at the bottom edge.",
      normalizePrior = false,
      labelResId = R.string.photocheck_rule_shoulders_visible_label,
      options =
        listOf(
          PhotoRuleOption(
            key = "pass_shoulders",
            description =
              "Upright frontal portrait or headshot of a person facing forward with head straight and neck, t-shirt, shirt collar, or shoulders visible.",
            displayReason = "Upright & level head pose",
          ),
          PhotoRuleOption(
            key = "fail_angled_selfie",
            description =
              "Crooked head tilted diagonally sideways toward one shoulder at a steep angle.",
            displayReason = "Head tilted sideways",
          ),
          PhotoRuleOption(
            key = "fail_chin_up",
            description =
              "Steep low-angle view looking up into the nostrils with the head tilted back toward the ceiling.",
            displayReason = "Chin raised / head tilted back",
          ),
          PhotoRuleOption(
            key = "fail_turned_away",
            description = "Side-turned head in profile looking away from the camera.",
            displayReason = "Head turned to side",
          ),
          PhotoRuleOption(
            key = "fail_bottom_cutoff",
            description =
              "Camera pointed too high at an empty wall above with the head cropped at the bottom edge.",
            displayReason = "Face too low / chin cut off",
          ),
        ),
    )

  private fun ruleNoGlasses(): PhotoRequirementRule =
    PhotoRequirementRule(
      id = "no_glasses",
      label = "No Eyeglasses or Sunglasses",
      statement = "Is the person's face natural and bare around the eyes?",
      positiveAnchor =
        "Headshot, selfie, or portrait of a person's natural face, bare open eyes, eyebrows, and skin.",
      negativeAnchor =
        "Thick plastic or wire eyeglass rims and optical spectacle lenses resting on the nose bridge, or tinted sunglasses shades and sun-blocking eyewear covering the eyes.",
      normalizePrior = false,
      labelResId = R.string.photocheck_rule_no_glasses_label,
      options =
        listOf(
          PhotoRuleOption(
            key = "pass_bare_eyes",
            description =
              "Headshot, selfie, or portrait of a person's natural face, bare open eyes, eyebrows, and skin.",
            displayReason = "No glasses or frames",
          ),
          PhotoRuleOption(
            key = "fail_eyeglasses",
            description =
              "Thick plastic or wire eyeglass rims and optical spectacle lenses resting on the nose bridge.",
            displayReason = "Eyeglasses worn",
          ),
          PhotoRuleOption(
            key = "fail_sunglasses",
            description = "Tinted sunglasses shades and sun-blocking eyewear covering the eyes.",
            displayReason = "Dark sunglasses worn",
          ),
        ),
    )

  private fun ruleFramingChestUp(): PhotoRequirementRule =
    PhotoRequirementRule(
      id = "framing_chest_up",
      label = "Uncovered Face & Head",
      statement = "Is the lower face uncovered (no mask or cap)?",
      positiveAnchor =
        "Person with visible nose, mouth, lips, and chin, and bare hair with no cap or mask.",
      negativeAnchor =
        "Face hidden behind a protective face mask covering nose and mouth and wearing a cap.",
      normalizePrior = false,
      labelResId = R.string.photocheck_rule_uncovered_face_label,
      options =
        listOf(
          PhotoRuleOption(
            key = "pass_chest_up",
            description =
              "Person with visible nose, mouth, lips, and chin, and bare hair with no cap or mask.",
            displayReason = "No mask, cap, or hat",
          ),
          PhotoRuleOption(
            key = "fail_mask_hat",
            description =
              "Face hidden behind a protective face mask covering nose and mouth and wearing a cap.",
            displayReason = "Mask or cap covering face/head",
          ),
        ),
    )

  private fun ruleOccupancy70Percent(): PhotoRequirementRule =
    PhotoRequirementRule(
      id = "occupancy_70_percent",
      label = "Proper Portrait Distance",
      statement = "Is the subject close enough to the camera (not standing far away)?",
      positiveAnchor = "Headshot, selfie, or head-and-shoulders portrait of a single person.",
      negativeAnchor =
        "Wide street scene with a distant person standing far away among crowds, trees, and buildings.",
      normalizePrior = false,
      labelResId = R.string.photocheck_rule_portrait_distance_label,
      options =
        listOf(
          PhotoRuleOption(
            key = "pass_70_pct",
            description = "Headshot, selfie, or head-and-shoulders portrait of a single person.",
            displayReason = "Good close-up portrait scale",
          ),
          PhotoRuleOption(
            key = "fail_too_small",
            description =
              "Wide street scene with a distant person standing far away among crowds, trees, and buildings.",
            displayReason = "Subject too far from camera",
          ),
        ),
    )

  /**
   * Streamlined 6-rule `Passport / ID` checklist tuned for robustness across skin tones and
   * indoor/outdoor lighting conditions while catching clear framing, pose, eyewear, and occlusion
   * violations.
   */
  private fun passportIdPack(): PhotoRulePack =
    PhotoRulePack(
      id = PACK_PASSPORT_ID,
      label = "Passport / ID",
      description =
        "Is the full head in frame, eyes open and looking at the camera, pose straight, with no glasses, cap, or mask?",
      domainContext = "",
      readinessPrompt = "",
      readinessRubric = emptyMap(),
      defaultSampleId = SAMPLE_COMPLIANT_1,
      labelResId = R.string.photocheck_pack_passport_label,
      descriptionResId = R.string.photocheck_pack_passport_desc,
      rules =
        listOf(
          ruleFullFace(),
          ruleEyesOpen(),
          ruleShouldersVisible(),
          ruleNoGlasses(),
          ruleFramingChestUp(),
          ruleOccupancy70Percent(),
        ),
    )

  /**
   * Employee badge / profile portrait 5-rule checklist where prescription eyeglasses are permitted,
   * while framing, open eyes, level pose, uncovered face, and portrait distance remain enforced.
   */
  private fun badgeProfilePack(): PhotoRulePack =
    PhotoRulePack(
      id = PACK_BADGE_PROFILE,
      label = "Badge / Profile",
      description =
        "Is the full head in frame, eyes open, pose straight, and face uncovered (eyeglasses allowed)?",
      domainContext = "",
      readinessPrompt = "",
      readinessRubric = emptyMap(),
      defaultSampleId = SAMPLE_COMPLIANT_1,
      labelResId = R.string.photocheck_pack_badge_label,
      descriptionResId = R.string.photocheck_pack_badge_desc,
      rules =
        listOf(
          ruleFullFace(),
          ruleEyesOpen(),
          ruleShouldersVisible(),
          ruleFramingChestUp(),
          ruleOccupancy70Percent(),
        ),
    )

  private fun customStarterPack(): PhotoRulePack =
    PhotoRulePack(
      id = PACK_CUSTOM,
      label = "Custom",
      description =
        "Is the head in frame with open eyes, a plain background, and an uncovered face? Edit to make it yours.",
      domainContext = "",
      readinessPrompt = "",
      readinessRubric = emptyMap(),
      defaultSampleId = SAMPLE_COMPLIANT_1,
      labelResId = R.string.photocheck_pack_custom_label,
      descriptionResId = R.string.photocheck_pack_custom_desc,
      rules =
        listOf(
          ruleFullFace().copy(isCustom = true),
          ruleEyesOpen().copy(isCustom = true),
          ruleNeutralBackground().copy(isCustom = true),
          ruleFramingChestUp().copy(isCustom = true),
        ),
    )
}
