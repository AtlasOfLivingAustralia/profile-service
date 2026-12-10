package au.org.ala.profile

import au.org.ala.names.search.HomonymException
import au.org.ala.profile.util.CloneAndDraftUtil
import au.org.ala.profile.util.ImageOption
import au.org.ala.profile.util.StorageExtension
import au.org.ala.profile.util.Utils
import com.google.common.base.Stopwatch
import grails.gorm.transactions.Transactional
import groovy.transform.stc.ClosureParams
import groovy.transform.stc.SimpleType
import org.apache.commons.lang3.StringUtils
import org.grails.core.artefact.DomainClassArtefactHandler
import org.springframework.web.multipart.MultipartFile

import java.text.SimpleDateFormat
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

@Transactional
class ProfileService extends BaseDataAccessService {

    VocabService vocabService
    NameService nameService
    UserService userService
    BieService bieService
    DoiService doiService
    AttachmentService attachmentService
    SearchService searchService
    MasterListService masterListService
    def grailsApplication

    Profile decorateProfile(Profile profile, boolean latest, boolean checkForChildren) {
        Stopwatch sw = new Stopwatch().start()

        def set = masterListService.getCombinedLowerCaseNamesListForUser(profile.opus)?.toSet()

        if (profile.classification) {
            def classifications = profile.draft && latest ? profile.draft.classification : profile.classification
            classifications.each { cl ->
                // only count children if requested to
                if (checkForChildren) {
                    cl.hasChildren = searchService.hasDescendantsByClassificationAndRank(cl.rank?.toLowerCase(), cl.name, profile.opus, true)
                }

                Profile relatedProfile = cl.guid? Profile.findByGuidAndOpusAndArchivedDateIsNull(cl.guid, profile.opus) : null
                if (!relatedProfile) {
                    relatedProfile = Profile.findByScientificNameAndOpusAndArchivedDateIsNull(cl.name, profile.opus)
                }

                if (set == null || (relatedProfile && set.contains(relatedProfile.scientificNameLower))) {
                    cl.profileId = relatedProfile?.uuid
                    cl.profileName = relatedProfile?.scientificName
                } else {
                    cl.profileId = null
                    cl.profileName = null
                }

            }

            log.debug("decorateProfile() - Get classification childCounts (Check for children $checkForChildren) profile ids and profileNames: $sw")
            sw.reset().start()

        }

        profile
    }

    Map checkName(String opusId, String name) {
        Map result = [providedName: name, providedNameDuplicates: [], matchedName: [:], matchedNameDuplicates: []]

        Opus opus = Opus.findByUuid(opusId)
        checkState opus

        // 1. search for the name as it was provided to check for duplicates, searching as both the scientific name and the full name
        List providedScientificNameDuplicates = findByName(name, opus)
        if (providedScientificNameDuplicates) {
            result.providedNameDuplicates = providedScientificNameDuplicates.collect {
                [profileId: it.uuid, scientificName: it.scientificName, fullName: it.fullName, nameAuthor: it.nameAuthor, rank: it.rank]
            }
        }

        // 2. attempt to match the name
        try {
            Map matchedName = nameService.matchName(name)
            if (matchedName) {
                result.matchedName = [scientificName: matchedName.scientificName, fullName: matchedName.fullName, nameAuthor: matchedName.nameAuthor, guid: matchedName.guid, rank: matchedName.rank]

                List matchedScientificNameDuplicates = findByName(result.matchedName.scientificName, opus)
                if (matchedScientificNameDuplicates) {
                    result.matchedNameDuplicates = matchedScientificNameDuplicates.collect {
                        [profileId: it.uuid, scientificName: it.scientificName, fullName: it.fullName, nameAuthor: it.nameAuthor, rank: it.rank]
                    }
                }
                List matchedFullNameDuplicates = findByName(result.matchedName.fullName, opus)
                if (matchedFullNameDuplicates) {
                    result.matchedNameDuplicates = matchedFullNameDuplicates.collect {
                        [profileId: it.uuid, scientificName: it.scientificName, fullName: it.fullName, nameAuthor: it.nameAuthor, rank: it.rank]
                    }
                }
            }
        } catch (HomonymException he) {
            result.matchedNameDuplicates = he.results.findResults {
                if (it.rank) {
                    def sciName = it.rankClassification.scientificName
                    def author = it.rankClassification.authorship
                    [profileId: it.id, scientificName: sciName, fullName: "${sciName} ${author}", nameAuthor: author, rank: it.rank?.rank, kingdom: it.rankClassification.kingdom]
                }
            }
        } catch (Exception e) {
            log.warn e.message
        }

        result
    }

    private List<Profile> findByName(String name, Opus opus) {
        Profile.withCriteria {
            eq "opus", opus

            or {
                ilike "scientificName", name
                ilike "fullName", name
                ilike "draft.scientificName", name
                ilike "draft.fullName", name
            }

            isNull "archivedDate" // ignore archived profiles during name checks
        }
    }

    Profile createProfile(String opusId, Map json) {
        createProfile(opusId, json) { profile ->
            if (!profile.profileStatus) {
                profile.profileStatus = Profile.STATUS_PARTIAL
            }
        }
    }

    /**
     * Create a profile in a given opus, with a given set of initial fields in the json Map.  The unsaved
     * profile is then passed to the populateProfile closure to allow the caller the opportunity to make
     * changes to the new profile before it is saved and autoDraftProfiles is applied.
     * @param opusId The Opus UUID
     * @param json The map of initial Profile properties
     * @param populateProfile A closure that takes a single Profile as the argument and can mutate the profile before saving.
     * @return The saved profile or null if the profile was not saved correctly.
     */
    Profile createProfile(String opusId, Map json,
                          @ClosureParams(value = SimpleType, options = "au.org.ala.profile.Profile") Closure<?> populateProfile) {
        checkArgument opusId
        checkArgument json

        Opus opus = Opus.findByUuid(opusId)

        checkState opus

        Profile profile = new Profile(json)
        profile.opus = opus

        Map matchedName = nameService.matchName(json.scientificName, [:], json.manuallyMatchedGuid ?: null)

        updateNameDetails(profile, matchedName, json.scientificName, json.manualHierarchy ?: [])

        if (userService.getUserId()) {
            Term term = vocabService.getOrCreateTerm("Author", opus.authorshipVocabUuid)
            profile.authorship = [new Authorship(category: term, text: userService.getUserForUserId(userService.getUserId()).displayName)]
        }

        if (json.manuallyMatchedGuid) {
            profile.manuallyMatchedName = true
        } else {
            profile.manuallyMatchedName = false
        }

        if (populateProfile) {
            populateProfile(profile)
        }

        boolean success = save profile

        if (!success) {
            profile = null
        } else if (opus.autoDraftProfiles) {
            toggleDraftMode(profile.uuid)
        }

        profile
    }

    /**
     * Lists all profiles in an opus.
     * @param opus The opus domain object
     * @param pageSize Size of returned result
     * @param startIndex page number of result to return
     * @param sort
     * @param order
     * @param includeArchived excludes archived profiles by default
     * @return
     */
    Map getProfiles (Opus opus, int pageSize = 20, int startIndex = 0, String sort = "scientificNameLower", String order = 'asc', String rankFilter = null) {
        List profiles
        int count
        if (rankFilter) {
            rankFilter = rankFilter.toLowerCase()
            profiles = Profile.findAllByOpusAndRankAndArchivedDateIsNull(opus, rankFilter, [max: pageSize, offset: startIndex, sort: sort, order: order])
            count =  Profile.countByOpusAndRankAndArchivedDateIsNull(opus, rankFilter)
        } else {
            profiles = Profile.findAllByOpusAndArchivedDateIsNull(opus, [max: pageSize, offset: startIndex, sort: sort, order: order])
            count =  Profile.countByOpusAndArchivedDateIsNull(opus)
        }

        [
                profiles: trimProfiles(profiles),
                count: count
        ]
    }

    def trimProfiles (List profiles) {
        profiles?.collect {
            [
                    uuid: it.uuid,
                    guid: it.guid,
                    opusId: it.opus?.uuid,
                    opusName: it.opus?.title,
                    opusShortName: it.opus?.shortName,
                    fullName: it.fullName,
                    nameAuthor: it.nameAuthor,
                    scientificName: it.scientificName,
                    profileStatus: it.profileStatus,
                    rank: it.rank,
                    nslNameIdentifier: it.nslNameIdentifier,
                    primaryImage: it.primaryImage,
                    createdDate: it.createdDate,
                    lastUpdated: it.lastUpdated

            ]
        }
    }

    Profile duplicateProfile(String opusId, Profile sourceProfile, Map json) {
        checkArgument sourceProfile

        createProfile(opusId, json) { profile ->
            // certain things cannot be cloned, such as ids, profile-specific properties like image config and the
            // occurrence query, and attachments
            profile.specimenIds = sourceProfile.specimenIds?.collect()
            profile.authorship = sourceProfile.authorship?.collect { CloneAndDraftUtil.cloneAuthorship(it) }
            profile.profileSettings = new ProfileSettings(autoFormatProfileName: json.profileSettings?.autoFormatProfileName, formattedNameText: json.profileSettings?.formattedNameText)
            //new ProfileSettings(formatNameWithNormalText: sourceProfile?.profileSettings?.formatNameWithNormalText)

            // For a draft profile
            if (sourceProfile.draft) {
                profile.uuid = UUID.randomUUID().toString()
                profile.draft = new DraftProfile()
                profile.draft.uuid = profile.uuid
                profile.draft.scientificName = profile.scientificName
                profile.draft.scientificNameLower = profile.scientificNameLower

                // attributes
                def uuidMap = [:]
                // copy published ones
                profile.draft.attributes = sourceProfile.attributes?.collect {
                    Attribute newAttribute = CloneAndDraftUtil.cloneAttribute(it, false)
                    newAttribute.uuid = UUID.randomUUID().toString()
                    uuidMap.put(it.uuid, newAttribute.uuid)
                    newAttribute
                }?.toList()
                // update values if any
                sourceProfile.draft.attributes?.each {
                    String uuid = it.uuid
                    Attribute existing = profile.draft.attributes.find { it.uuid == uuidMap[uuid] }
                    if (existing) {
                        existing.title = it.title
                        existing.text = it.text
                    } else {
                        Attribute newAttribute = CloneAndDraftUtil.cloneAttribute(it, false)
                        newAttribute.uuid = UUID.randomUUID().toString()
                        profile.draft.attributes << newAttribute
                    }
                }

                // links
                profile.draft.links = sourceProfile.links?.collect {
                    Link newLink = CloneAndDraftUtil.cloneLink(it, false)
                    newLink.uuid = UUID.randomUUID().toString()
                    uuidMap.put(it.uuid, newLink.uuid)

                }?.toList()
                sourceProfile.draft.links?.each {
                    String uuid = it.uuid
                    Link existing = profile.draft.links.find { it.uuid == uuidMap[uuid] }
                    if (existing) {
                        existing.title = it.title
                        existing.url = it.url
                        existing.description = it.description
                    } else {
                        Link newLink = CloneAndDraftUtil.cloneLink(it, false)
                        newLink.uuid = UUID.randomUUID().toString()
                        profile.draft.links << newLink
                    }
                }

                // Biodiversity Heritage Library references
                profile.draft.bhlLinks = sourceProfile.bhlLinks?.collect {
                    Link newLink = CloneAndDraftUtil.cloneLink(it, false)
                    newLink.uuid = UUID.randomUUID().toString()
                    uuidMap.put(it.uuid, newLink.uuid)
                }?.toList()
                sourceProfile.draft.bhlLinks?.each {
                    String uuid = it.uuid
                    Link existing = profile.draft.bhlLinks.find { it.uuid == uuidMap[uuid] }
                    if (existing) {
                        existing.title = it.title
                        existing.url = it.url
                        existing.description = it.description
                    } else {
                        Link newLink = CloneAndDraftUtil.cloneLink(it, false)
                        newLink.uuid = UUID.randomUUID().toString()
                        profile.draft.bhlLinks << newLink
                    }
                }

                // Bibliography
                profile.draft.bibliography = sourceProfile.bibliography?.collect {
                    Bibliography newBb = CloneAndDraftUtil.cloneBibliography(it, false)
                    newBb.uuid = UUID.randomUUID().toString()
                    uuidMap.put(it.uuid, newBb.uuid)
                }?.toList()
                sourceProfile.draft.bibliography?.each {
                    String uuid = it.uuid
                    Bibliography existing = profile.draft.bibliography.find { it.uuid == uuidMap[uuid] }
                    if (existing) {
                        existing.text = it.text
                        existing.order = it.order
                    } else {
                        Bibliography newBb = CloneAndDraftUtil.cloneBibliography(it, false)
                        newBb.uuid = UUID.randomUUID().toString()
                        profile.draft.bibliography << newBb
                    }
                }

            } else {
                def attributes = sourceProfile.attributes?.collect {
                    Attribute newAttribute = CloneAndDraftUtil.cloneAttribute(it, false)
                    newAttribute.uuid = UUID.randomUUID().toString()
                    newAttribute
                }
                attributes.each {
                    profile.addToAttributes(it)
                }

                profile.links = sourceProfile.links?.collect { CloneAndDraftUtil.cloneLink(it, false) }
                profile.links?.each {
                    it.uuid = UUID.randomUUID().toString()
                }
                profile.bhlLinks = sourceProfile.bhlLinks?.collect { CloneAndDraftUtil.cloneLink(it, false) }
                profile.bhlLinks?.each {
                    it.uuid = UUID.randomUUID().toString()
                }
                profile.bibliography = sourceProfile.bibliography?.collect { CloneAndDraftUtil.cloneBibliography(it, false) }
                profile.bibliography?.each {
                    it.uuid = UUID.randomUUID().toString()
                }
            }
        }
    }

    private void updateNameDetails(profile, Map matchedName, String providedName, List manualHierarchy) {
        if (matchedName) {
            if (providedName.equalsIgnoreCase(matchedName.fullName) || providedName.equalsIgnoreCase(matchedName.scientificName)) {
                profile.scientificName = matchedName.scientificName
                profile.fullName = matchedName.fullName
                profile.nameAuthor = matchedName.nameAuthor
            } else {
                profile.scientificName = providedName
                profile.fullName = providedName
                profile.nameAuthor = null
            }
            profile.matchedName = new Name(matchedName)
            profile.guid = matchedName.guid
        } else {
            profile.scientificName = providedName
            profile.fullName = providedName
            profile.matchedName = null
            profile.nameAuthor = null
            profile.guid = null
            profile.classification = []
            profile.rank = null

            profile.markDirty('classification')
        }

        populateTaxonHierarchy(profile, manualHierarchy)

        // try to match the name against the NSL. If we get a match, and there is currently no name author, use the author from the NSL match
        Map matchedNSLName = nameService.matchNSLName(providedName, profile.rank)
        if (matchedNSLName) {
            profile.nslNameIdentifier = matchedNSLName.nslIdentifier
            profile.nslProtologue = matchedNSLName.nslProtologue
            if (!profile.nameAuthor) {
                profile.nameAuthor = matchedNSLName.nameAuthor
            }
        } else {
            profile.nslNameIdentifier = null
            profile.nslNomenclatureIdentifier = null
            profile.nslProtologue = null
        }
    }

    void renameProfile(String profileId, Map json) {
        checkArgument profileId
        checkArgument json

        def profile = Profile.findByUuid(profileId)
        checkState profile

        if (json.newName) {
            Map matchedName = nameService.matchName(json.newName, [:], json.manuallyMatchedGuid ?: null)

            updateNameDetails(profileOrDraft(profile), matchedName, json.newName, json.manualHierarchy ?: [])
        }

        if (json.clearMatch?.booleanValue()) {
            updateNameDetails(profileOrDraft(profile), null, profileOrDraft(profile).scientificName, json.manualHierarchy ?: [])
        }

        if (json.manuallyMatchedGuid) {
            profile.manuallyMatchedName = true
        } else {
            profile.manuallyMatchedName = false
        }

        boolean success = save profile

        if (!success) {
            profile = null
        }

        profile
    }

    void populateTaxonHierarchy(profile, List manualHierarchy = []) {
        if (!profile) {
            return
        }

        if (profile.guid) {
            List classificationJson = bieService.getClassification(profile.guid)

            if (classificationJson) {
                profile.classification = classificationJson.collect {
                    // the classifications returned from the BIE service are in descending order, so the last one will be
                    // the rank for the profile
                    profile.rank = it.rank

                    new Classification(rank: it.rank, guid: it.guid, name: it.scientificName)
                }

                Map speciesProfile = bieService.getSpeciesProfile(profile.guid)
                profile.taxonomyTree = speciesProfile?.taxonConcept?.infoSourceName
                profile.manualClassification = false
            } else {
                log.info("Unable to find species classification for ${profile.scientificName}, with GUID ${profile.guid}")
            }
        } else if (manualHierarchy) {
            // If there is a matched name, then the classification (aka taxonomic hierarchy) will always be derived from
            // the matched name.
            // If there is no matched name, then the user could have specified the hierarchy. In that case, the hierarchy
            // will be in the opposite order (lowest rank first since the user enters the parent of the profile - i.e.
            // they work up the hierarchy, not down - whereas we need to store in highest rank first).
            // The manual hierarchy could have some unknown items in it, and it could have 1 recognised name.
            // If we have a recognised name, then the hierarchy from that point UP needs to be derived from the name.
            profile.classification = []
            profile.markDirty('classification')

            // The profile's rank will be stored in the first element of the manually entered hierarchy
            profile.rank = manualHierarchy[0].rank

            manualHierarchy.reverse().each { manualHierarchyItem ->
                // The manually selected hierarchy item could be one of (mutually exclusive):
                // 1. A name from the ALA name index, in which case the guid will be the LSID/GUID of the Name; or
                // 2. Another profile, in which case the guid will be the UUID of the parent profile; or
                // 3. Another unrecognised name that does not have a profile, in which case the guid will be null

                if (manualHierarchyItem.guid && Utils.isUuid(manualHierarchyItem.guid)) {
                    Profile parent = Profile.findByUuid(manualHierarchyItem.guid)
                    parent?.classification?.each {
                        profile.classification << new Classification(rank: it.rank ?: "", guid: it.guid, name: it.name)
                    }
                } else if (manualHierarchyItem.guid && !Utils.isUuid(manualHierarchyItem.guid)) {
                    List derivedHierarchy = bieService.getClassification(manualHierarchyItem.guid)
                    derivedHierarchy.each {
                        profile.classification << new Classification(rank: it.rank ?: "", guid: it.guid, name: it.scientificName)
                    }
                } else {
                    profile.classification << new Classification(name: manualHierarchyItem.name, guid: manualHierarchyItem.guid, rank: manualHierarchyItem.rank ?: "")
                }
            }

            profile.manualClassification = true
        }
    }

    Profile archiveProfile(String profileId, String archiveComment) {
        checkArgument profileId
        checkArgument archiveComment

        Profile profile = Profile.findByUuid(profileId)
        checkState profile

        profile.archiveComment = archiveComment
        profile.archivedBy = userService.getUserForUserId(userService.getUserId()).displayName
        profile.archivedDate = new Date()
        profile.archivedWithName = profile.scientificName
        profile.scientificName = "${profile.scientificName} (Archived ${new SimpleDateFormat('dd/MM/yyyy H:mm a').format(profile.archivedDate)})"

        save profile

        profile
    }

    Profile restoreArchivedProfile(String profileId, String newName = null) {
        checkArgument profileId

        Profile profile = Profile.findByUuid(profileId)
        checkState profile

        if (newName && Profile.findByOpusAndScientificName(profile.opus, newName)) {
            throw new IllegalStateException("A profile already exists with the name ${newName}")
        } else if (!newName && Profile.findByOpusAndScientificName(profile.opus, profile.archivedWithName)) {
            throw new IllegalStateException("A profile already exists with the name ${profile.archivedWithName}. Provide a new unique name.")
        }

        profile.archiveComment = null
        profile.archivedBy = null
        profile.archivedDate = null
        profile.scientificName = newName ?: profile.archivedWithName
        profile.archivedWithName = null

        save profile

        profile
    }

    boolean deleteProfile(String profileId) {
        checkArgument profileId

        Profile profile = Profile.findByUuid(profileId)
        checkState profile

        if (profile.publications) {
            throw new IllegalStateException("Profiles with published versions cannot be deleted. Use the archive option instead.")
        }

        delete profile
    }

    boolean discardDraftChanges(String profileId) {
        checkArgument profileId

        Profile profile = Profile.findByUuid(profileId)
        checkState profile

        if (!profile.draft) {
            return false
        }

        String opusId = profile.opus.uuid
        String profileUuid = profile.uuid

        List<Attachment> draftAttachments =
            new ArrayList<Attachment>(profile.draft.attachments ?: [])

        Set<String> publishedAttachmentIds =
            (profile.attachments ?: []).collect { it.uuid } as Set<String>

        // Save the profile without the draft before deleting any files.
        def originalDraft = profile.draft
        profile.draft = null

        try {
            if (!save(profile)) {
                throw new IllegalStateException(
                    "Failed to discard draft for profile ${profileUuid}"
                )
            }
        } catch (Exception e) {
            profile.draft = originalDraft
            throw e
        }

        draftAttachments.each { Attachment attachment ->

            // Remove staged sound replacements associated with this draft.
            if (attachment.type == Attachment.TYPE_SOUND) {
                try {
                    attachmentService.deleteDraftSoundReplacements(
                        opusId,
                        profileUuid,
                        attachment.uuid
                    )
                } catch (IOException e) {
                    log.warn(
                        "Failed to clean up staged sound replacement ${attachment.uuid}",
                        e
                    )
                }
            }

            // Remove files uploaded exclusively into the discarded draft.
            if (!publishedAttachmentIds.contains(attachment.uuid) &&
                attachment.filename) {

                boolean deleted = attachmentService.deleteAttachment(
                    opusId,
                    profileUuid,
                    attachment.uuid,
                    Utils.getFileExtension(attachment.filename)
                )

                if (!deleted) {
                    log.warn(
                        "Failed to delete draft-only attachment file ${attachment.uuid}"
                    )
                }
            }
        }

        true
    }

    boolean toggleDraftMode(String profileId, boolean publish = false) {
        checkArgument profileId

        Profile profile = Profile.findByUuid(profileId)
        checkState profile

        if (profile.draft && publish) {
            // Record removed attachments, but preserve their files until publication succeeds.
            List<Attachment> removedPublishedAttachments =
                (profile.attachments ?: []).findAll { attachment ->
                    !profile.draft.attachments?.any { it.uuid == attachment.uuid }
                }

            // Prepare staged sound replacements and preserve any files that
            // would be overwritten during publication.
            List<Map> soundReplacements = []

            try {
                profile.draft.attachments?.each { draftAttachment ->
                    if (draftAttachment.type == Attachment.TYPE_SOUND) {
                        String extension = Utils.getFileExtension(draftAttachment.filename)

                        File staged = attachmentService.getDraftSoundReplacement(
                            profile.opus.uuid,
                            profile.uuid,
                            draftAttachment.uuid,
                            extension
                        )

                        if (staged) {
                            Attachment publishedAttachment = profile.attachments?.find {
                                it.uuid == draftAttachment.uuid
                            }

                            String publishedExtension = publishedAttachment ?
                                Utils.getFileExtension(publishedAttachment.filename) : null

                            File destination = new File(
                                attachmentService.getPath(
                                    profile.opus.uuid,
                                    profile.uuid,
                                    draftAttachment.uuid,
                                    extension
                                )
                            )

                            File backup = destination.exists() ?
                                attachmentService.backupPublishedSound(
                                    profile.opus.uuid,
                                    profile.uuid,
                                    draftAttachment.uuid,
                                    extension
                                ) : null

                            soundReplacements << [
                                attachmentId: draftAttachment.uuid,
                                extension: extension,
                                publishedExtension: publishedExtension,
                                destination: destination,
                                backup: backup
                            ]
                        }
                    }
                }
            } catch (Exception e) {
                soundReplacements.each { replacement ->
                    replacement.backup?.delete()
                }
                throw e
            }

            try {
                if (!TransactionSynchronizationManager.isSynchronizationActive() ||
                    !TransactionSynchronizationManager.isActualTransactionActive()) {
                    soundReplacements.each { replacement ->
                        (replacement.backup as File)?.delete()
                    }
                    throw new IllegalStateException(
                        "An active transaction is required to publish profile ${profile.uuid}"
                    )
                }

                TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {

                        @Override
                        void afterCompletion(int status) {
                            if (status == TransactionSynchronization.STATUS_COMMITTED) {
                                try {
                                    cleanupPublishedAttachments(
                                        profile,
                                        soundReplacements,
                                        removedPublishedAttachments
                                    )
                                } catch (Exception e) {
                                    log.error(
                                        "Failed to clean up attachments for profile ${profile.uuid}",
                                        e
                                    )
                                }

                            } else if (status == TransactionSynchronization.STATUS_ROLLED_BACK) {
                                restorePublishedSounds(soundReplacements, null)

                                soundReplacements.each { replacement ->
                                    File backup = replacement.backup as File

                                    // Keep backups if restoration was unsuccessful.
                                    if (backup && (!replacement.promotionStarted || replacement.restored)) {
                                        if (backup.exists() && !backup.delete()) {
                                            log.warn(
                                                "Failed to delete recovered sound backup ${replacement.attachmentId}"
                                            )
                                        }
                                    }
                                }

                            } else {
                                log.error(
                                    "Unknown publication transaction outcome for profile ${profile.uuid}; retaining sound backups for recovery"
                                )
                            }
                        }
                    }
                )

                // Promote staged recordings before publishing their metadata.
                soundReplacements.each { replacement ->
                    replacement.promotionStarted = true

                    attachmentService.publishDraftSoundReplacement(
                        profile.opus.uuid,
                        profile.uuid,
                        replacement.attachmentId as String,
                        replacement.extension as String
                    )
                }

                CloneAndDraftUtil.updateProfileFromDraft(profile)

                Set<Attribute> attributesToDelete = profile.attributes.findAll {
                    String uuid = it.uuid
                    profile.draft.attributes.find { it.uuid == uuid } == null
                }

                profile.draft = null

                attributesToDelete.each {
                    profile.attributes.remove(it)
                    delete it
                }

                if (!save(profile)) {
                    throw new IllegalStateException(
                        "Failed to publish profile ${profile.uuid}"
                    )
                }

            } catch (Exception publicationError) {
                restorePublishedSounds(soundReplacements, publicationError)
                throw publicationError
            }

            return true
        } else {
            profile.draft = profile.draft ?: CloneAndDraftUtil.createDraft(profile)

            if (userService.getUserId()) {
                profile.draft.createdBy = userService.getUserForUserId(userService.getUserId()).displayName
            } else {
                log.debug("No user ID when switching profile to draft")
            }

            save profile
        }
    }

    private void restorePublishedSounds(
        List<Map> soundReplacements,
        Exception publicationError
    ) {
        soundReplacements.reverseEach { replacement ->
            if (replacement.promotionStarted && !replacement.restored) {
                try {
                    File destination = replacement.destination as File
                    File backup = replacement.backup as File

                    if (backup) {
                        java.nio.file.Files.copy(
                            backup.toPath(),
                            destination.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING
                        )
                    } else {
                        java.nio.file.Files.deleteIfExists(
                            destination.toPath()
                        )
                    }

                    replacement.restored = true

                } catch (Exception restoreError) {
                    log.error(
                        "Failed to restore sound ${replacement.attachmentId}",
                        restoreError
                    )

                    if (publicationError) {
                        publicationError.addSuppressed(restoreError)
                    }
                }
            }
        }
    }


    private void restoreDirectPublishedSound(Map replacement) {
        File destination = replacement.destination as File
        File backup = replacement.backup as File

        if (backup?.exists()) {
            java.nio.file.Files.copy(
                backup.toPath(),
                destination.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
        } else if (replacement.destinationExisted == false && destination) {
            java.nio.file.Files.deleteIfExists(destination.toPath())
        } else {
            throw new IllegalStateException(
                "Published sound backup is missing for ${replacement.attachmentId}"
            )
        }

        if (backup?.exists() && !backup.delete()) {
            log.warn("Failed to delete recovered sound backup ${backup}")
        }
    }

    private void registerPublishedSoundReplacementRecovery(Profile profile, Map replacement) {
        TransactionSynchronizationManager.registerSynchronization(
            new TransactionSynchronization() {

                @Override
                void afterCompletion(int status) {
                    File destination = replacement.destination as File
                    File backup = replacement.backup as File

                    if (status == TransactionSynchronization.STATUS_COMMITTED) {
                        try {
                            if (replacement.oldExtension &&
                                replacement.oldExtension != replacement.newExtension) {

                                File oldFile = attachmentService.getAttachment(
                                    profile.opus.uuid,
                                    profile.uuid,
                                    replacement.attachmentId as String,
                                    replacement.oldExtension as String
                                )

                                if (oldFile && !oldFile.delete()) {
                                    log.warn("Failed to delete obsolete published sound ${oldFile}")
                                }
                            }

                            if (backup?.exists() && !backup.delete()) {
                                log.warn("Failed to delete sound backup ${backup}")
                            }
                        } catch (Exception e) {
                            log.error(
                                "Failed to clean up published sound ${replacement.attachmentId}",
                                e
                            )
                        }

                    } else if (status == TransactionSynchronization.STATUS_ROLLED_BACK) {
                        try {
                            restoreDirectPublishedSound(replacement)
                        } catch (Exception e) {
                            log.error(
                                "Failed to restore published sound ${replacement.attachmentId}",
                                e
                            )
                            // Retain any available backup for manual recovery.
                        }

                    } else {
                        log.error(
                            "Unknown transaction outcome for sound ${replacement.attachmentId}; retaining backup"
                        )
                    }
                }
            }
        )
    }


    private void cleanupPublishedAttachments(Profile profile, List<Map> soundReplacements, List<Attachment> removedPublishedAttachments) {
        // Clean up sound replacements after successful publication.
        soundReplacements.each { replacement ->
            String attachmentId = replacement.attachmentId as String
            String newExtension = replacement.extension as String
            String oldExtension = replacement.publishedExtension as String

            // Remove the original file if its extension changed.
            if (oldExtension && oldExtension != newExtension) {
                try {
                    File oldFile = attachmentService.getAttachment(
                        profile.opus.uuid,
                        profile.uuid,
                        attachmentId,
                        oldExtension
                    )

                    if (oldFile && !oldFile.delete()) {
                        log.warn("Failed to delete obsolete sound file ${attachmentId}.${oldExtension}")
                    }
                } catch (Exception e) {
                    log.warn("Failed to clean up obsolete sound ${attachmentId}", e)
                }
            }

            // Remove the staged replacement.
            try {
                attachmentService.deleteDraftSoundReplacements(
                    profile.opus.uuid,
                    profile.uuid,
                    attachmentId
                )
            } catch (Exception e) {
                log.warn("Failed to clean up staged sound ${attachmentId}", e)
            }

            // Remove the temporary backup.
            File backup = replacement.backup as File

            if (backup?.exists() && !backup.delete()) {
                log.warn("Failed to delete sound backup for ${attachmentId}")
            }
        }

        // Remove files belonging to attachments deleted from the published profile.
        removedPublishedAttachments.each { Attachment attachment ->
            if (attachment.filename) {
                boolean deleted = attachmentService.deleteAttachment(
                    profile.opus.uuid,
                    profile.uuid,
                    attachment.uuid,
                    Utils.getFileExtension(attachment.filename)
                )

                if (!deleted) {
                    log.warn("Failed to delete removed attachment file ${attachment.uuid}")
                }
            }
        }
    }

    def profileOrDraft(Profile profile) {
        profile.draft ?: profile
    }

    Profile updateProfile(String profileId, Map json) {
        checkArgument profileId
        checkArgument json

        Profile profile = Profile.findByUuid(profileId)
        checkState profile

        if (json.containsKey("nslNomenclatureIdentifier")) {
            profileOrDraft(profile).nslNomenclatureIdentifier = json.nslNomenclatureIdentifier ?: null
        }

        if (json.containsKey("showLinkedOpusAttributes")) {
            profileOrDraft(profile).showLinkedOpusAttributes = json.showLinkedOpusAttributes as Boolean
        }

        if (json.containsKey("occurrenceQuery")) {
            profileOrDraft(profile).occurrenceQuery = json.occurrenceQuery ?: null
        }

        if (json.containsKey("isCustomMapConfig") && json.isCustomMapConfig) {
            profileOrDraft(profile).isCustomMapConfig = true
            profileOrDraft(profile).occurrenceQuery = json.occurrenceQuery ?: null
        } else {
            profileOrDraft(profile).isCustomMapConfig = false;
            profileOrDraft(profile).occurrenceQuery = null
        }

        saveImages(profile, json, true)

        saveSpecimens(profile, json, true)

        saveBibliography(profile, json, true)

        saveAuthorship(profile, json, true)

        saveProfileSettings(profile, json, true)

        boolean success = save profile

        if (!success) {
            profile = null
        }

        profile
    }

    boolean saveSpecimens(Profile profile, Map json, boolean deferSave = false) {
        checkArgument profile
        checkArgument json

        if (json.containsKey("specimenIds")) {
            profileOrDraft(profile).specimenIds = []
            profileOrDraft(profile).markDirty('specimenIds')

            if (json.specimenIds) {
                profileOrDraft(profile).specimenIds.addAll(json.specimenIds)
            }

            if (!deferSave) {
                save profile
            }
        }
    }

    boolean saveAuthorship(Profile profile, Map json, boolean deferSave = false) {
        if (json.containsKey("authorship")) {
            profileOrDraft(profile).authorship = []
            profileOrDraft(profile).markDirty('authorship')

            if (json.authorship) {
                profileOrDraft(profile).authorship = json.authorship.collect {
                    Term term = vocabService.getOrCreateTerm(it.category,
                            profile.opus.authorshipVocabUuid)
                    new Authorship(category: term, text: it.text)
                }
            }

            if (!deferSave) {
                save profile
            }
        }
    }

    boolean saveAuthorship(String profileId, Map json) {
        checkArgument profileId
        checkArgument json

        Profile profile = Profile.findByUuid(profileId)
        checkState profile

        saveAuthorship(profile, json)
    }

    boolean saveProfileSettings(Profile profile, Map json, boolean deferSave = false) {
        if (json.containsKey("profileSettings")) {
            if (json.profileSettings) {
                if (!profileOrDraft(profile).profileSettings) {
                    profileOrDraft(profile).profileSettings =
                            new ProfileSettings(autoFormatProfileName: json.profileSettings?.autoFormatProfileName, formattedNameText: json.profileSettings?.formattedNameText)
                } else {
                    profileOrDraft(profile).profileSettings.autoFormatProfileName = json.profileSettings?.autoFormatProfileName
                    profileOrDraft(profile).profileSettings.formattedNameText = json.profileSettings?.formattedNameText
                }
            }
            if (!deferSave) {
                save profile
            }
        }
    }

    boolean saveProfileSettings(String profileId, Map json) {
        checkArgument profileId
        checkArgument json

        Profile profile = Profile.findByUuid(profileId)
        checkState profile

        saveProfileSettings(profile, json)
    }

    boolean saveImages(Profile profile, Map json, boolean deferSave = false) {
        checkArgument profile
        checkArgument json

        def profileOrDraft = profileOrDraft(profile)

        if (json.containsKey('primaryImage')) {
            profileOrDraft.primaryImage = json.primaryImage ?: null
        }

        if (json.containsKey("imageSettings")) {
            // Dirty checking in Grails 3 is disabled when property is assigned a new object like below.
            // Therefore, GORM needs to explicitly know property has changed to write it to DB.
            profileOrDraft.imageSettings = [:]
            profileOrDraft.markDirty('imageSettings')

            if (json.imageSettings) {
                profileOrDraft.imageSettings = json.imageSettings.collectEntries {
                    ImageOption imageDisplayOption = it.displayOption ?
                            ImageOption.byName(it.displayOption, profile.opus.approvedImageOption) :
                            profile.opus.approvedImageOption
                    if (imageDisplayOption == profile.opus.approvedImageOption) {
                        imageDisplayOption = null
                    }

                    [(it.imageId): new ImageSettings(imageDisplayOption: imageDisplayOption, caption: it.caption ?: '')]
                }
            }
        }

        if (!deferSave) {
            save profile
        }
    }

    boolean recordStagedImage(String profileId, Map json) {
        checkArgument profileId
        checkArgument json

        Profile profile = Profile.findByUuid(profileId)
        checkState profile
        checkState profile.draft
        // can only stage images for a draft profile - otherwise images are to be automatically updated

        boolean success = recordImage(profile.draft.stagedImages, json)
        profile.draft.markDirty('stagedImages')

        if (success) {
            if (json.action == "delete") {
                profile.imageDisplayOptions?.remove(json.imageId)
            }
            success = save profile
        } else {
            log.error "Failed to record image (prior to saving the profile)"
        }

        success
    }

    boolean recordPrivateImage(String profileId, Map json) {
        checkArgument profileId
        checkArgument json

        Profile profile = Profile.findByUuid(profileId)
        checkState profile

        boolean success = recordImage(profileOrDraft(profile).privateImages, json)

        if (success) {
            if (json.action == "delete") {
                profile.imageDisplayOptions?.remove(json.imageId)
            }
            success = save profile
        } else {
            log.error "Failed to record image (prior to saving the profile)"
        }

        success
    }

    private static boolean recordImage(List<LocalImage> imageStore, Map json) {
        boolean success = false
        if (json.action == "add") {
            LocalImage image = new LocalImage()
            image.creator = json.multimedia[0].creator
            image.created = json.multimedia[0].created
            image.description = json.multimedia[0].description
            image.imageId = json.imageId
            image.licence = json.multimedia[0].licence
            image.originalFileName = json.multimedia[0].originalFilename
            image.rights = json.multimedia[0].rights
            image.rightsHolder = json.multimedia[0].rightsHolder
            image.title = json.multimedia[0].title
            image.contentType = json.multimedia[0].contentType

            imageStore << image
            success = true
        } else if (json.action == "delete") {
            LocalImage image = imageStore.find { it.imageId == json.imageId }
            success = imageStore.remove(image)
        }

        success
    }

    boolean saveBibliography(Profile profile, Map json, boolean deferSave = false) {
        checkArgument profile
        checkArgument json

        if (json.containsKey('bibliography')) {
            profileOrDraft(profile).bibliography = []
            profileOrDraft(profile).markDirty('bibliography')

            if (json.bibliography) {
                profileOrDraft(profile).bibliography = json.bibliography.collect {
                    new Bibliography(
                            uuid: it.uuid ?: UUID.randomUUID().toString(),
                            text: it.text,
                            order: it.order)
                }
            }

            if (!deferSave) {
                save profile
            }
        }
    }

    Map updateDocument(Profile originalProfile, Map newDocument, String id) {
        checkArgument originalProfile
        checkArgument newDocument
        checkArgument id

        def profile = profileOrDraft(originalProfile)

        if (!profile.documents) {
            profile.documents = new ArrayList<Document>()
        }

        Document existingDocument = profile.documents.find {
            it.documentId == id
        }

        if (!existingDocument) {
            def error = "Error updating document - no such id ${id}"
            log.error error
            return [status: 'error', error: error]
        }

        try {
            Map properties = new LinkedHashMap(newDocument)
            properties.remove('documentId')
            properties.remove('id')

            updateDocumentProperties(existingDocument, properties)
            if (!save(originalProfile)) {
                Profile.withSession { session -> session.clear() }
                def error = "Error updating document ${id} - Profile validation failed"
                return [status: 'error', error: error]
            }
            return [status: 'ok', documentId: existingDocument.documentId, url: existingDocument.url]
        } catch (Exception e) {
            Profile.withSession { session -> session.clear() }
            def error = "Error updating document ${id} - ${e.message}"
            log.error error, e
            return [status: 'error', error: error]
        }
    }

    /**
     * Updates all properties other than 'id' and converts date strings to BSON dates.
     *
     * Note that dates are assumed to be ISO8601 in UTC with no millisecs
     *
     * Booleans must be handled explicitly because the JSON string "false" will by truthy if just
     *  assigned to a boolean property.
     *
     * @param o the domain instance
     * @param props the properties to use
     */
    private updateProperties(o, props) {
        assert grailsApplication
        def domainDescriptor = grailsApplication.getArtefact(DomainClassArtefactHandler.TYPE,
                o.getClass().name)
        props.remove('id')
        props.remove('api_key')  // don't ever let this be stored in public data
        props.remove('lastUpdated') // in case we are loading from dumped data
        props.each { k, v ->
            log.debug "updating ${k} to ${v}"
            /*
             * Checks the domain for properties of type Date and converts them.
             * Expects dates as strings in the form 'yyyy-MM-ddThh:mm:ssZ'. As indicated by the 'Z' these must be
             * UTC time. They are converted to java dates by forcing a zero time offset so that local timezone is
             * not used. All conversions to and from local time are the responsibility of the service consumer.
             */
            if (v instanceof String && domainDescriptor.hasProperty(k) && domainDescriptor?.getPropertyByName(k)?.getType() == Date) {
                v = v ? parse(v) : null
            }
            if (v == "false") {
                v = false
            }
            if (v == "null") {
                v = null
            }
            o[k] = v
        }
        // always flush the updateDocument so that that any exceptions are caught before the service returns
        o.save(flush: true, failOnError: true)
        if (o.hasErrors()) {
            log.error("has errors:")
            o.errors.each { log.error it?.toString() }
            throw new Exception(o.errors[0] as String);
        }
    }


    boolean saveBHLLinks(String profileId, Map json, boolean deferSave = false) {
        checkArgument profileId
        checkArgument json

        Profile profile = Profile.findByUuid(profileId)
        checkState profile

        if (json.containsKey("links")) {
            profileOrDraft(profile).bhlLinks = []
            profileOrDraft(profile).markDirty('bhlLinks')

            if (json.links) {
                profileOrDraft(profile).bhlLinks = json.links.collect {
                    Link link = new Link(uuid: it.uuid ?: UUID.randomUUID().toString())
                    link.url = it.url
                    link.title = it.title
                    link.description = it.description
                    link.fullTitle = it.fullTitle
                    link.edition = it.edition
                    link.publisherName = it.publisherName
                    link.doi = it.doi
                    link
                }
            }

            if (!deferSave) {
                save profile
            }
        }
    }

    boolean saveLinks(String profileId, Map json, boolean deferSave = false) {
        checkArgument profileId
        checkArgument json

        Profile profile = Profile.findByUuid(profileId)
        checkState profile

        if (json.containsKey("links")) {
            profileOrDraft(profile).links = []
            profileOrDraft(profile).markDirty('links')

            if (json.links) {
                profileOrDraft(profile).links = json.links.collect {
                    Link link = new Link(uuid: it.uuid ?: UUID.randomUUID().toString())
                    link.url = it.url
                    link.title = it.title
                    link.description = it.description
                    link
                }
            }

            if (!deferSave) {
                save profile
            }
        }
    }

    /**
     *  Related Business Capability:  Allow users to keep historical versions of their profiles
     *  Related Application Feature: Save Snapshot Version feature of Profile Hub
     *
     *  A publication is either a PDF of the profile as a versioned snapshot in time OR
     *  if the profile has additional attachments, a ZIP file containing the profile PDF and
     *  any other file attachments.
     *
     * @param profileId
     * @param file - a pdf of the Profile that has already been generated and sent to this service
     * @return
     */
    def savePublication(String profileId, MultipartFile file) {
        checkArgument profileId
        checkArgument file

        Profile profile = Profile.findByUuid(profileId)

        checkState profile

        if (!profile.publications) {
            profile.publications = []
            profile.markDirty('publications')
        }

        Publication publication = new Publication()
        publication.title = profile.scientificName
        publication.authors = profile.authorship.find { it.category.name ==~ /\b(?i)author.*/ }?.text
        publication.publicationDate = new Date()
        publication.userId = userService.getUserId()
        publication.uuid = UUID.randomUUID().toString()
        if (profile.publications) {
            publication.version = profile.publications.sort { it.version }.last().version ?: profile.publications.size()
            publication.version += 1
        } else {
            publication.version = 1
        }

        Map doiResult = doiService.mintDOI(profile.opus, publication, profile)
        if (doiResult.status == "success") {
            publication.doi = doiResult.doi

            if (profile.attachments) {
                String fileName = "${grailsApplication.config.snapshot.directory}/${publication.uuid}.zip"
                savePublicationWithAttachments(profile, file, fileName)
                publication.setFileType(StorageExtension.ZIP)
            } else {
                String fileName = "${grailsApplication.config.snapshot.directory}/${publication.uuid}.pdf"
                //this copies the incoming 'file' data into a file object and saves this object to the file system
                file.transferTo(new File(fileName))
                publication.setFileType(StorageExtension.PDF)
            }
            profile.publications << publication
            save profile
            publication
        } else {
            doiResult
        }
    }

    File getPublicationFile(String publicationId) {
        checkArgument publicationId
        String extension = determineFileExtension(publicationId)
        String fileName = "${grailsApplication.config.snapshot.directory}/${publicationId}${extension}"

        new File(fileName)
    }

    /**
     * Makes and saves a publication for a profile that has attachments when user clicks
     * createDocument snapshot version on Profile-Hub.
     * Takes the profile data, as sent via Profile-Hub as a multipartFile and all attachments for
     * this profile, bundles them up into a zip file and saves them to disk
     * @param profile
     * @param multipartFile - what will become a pdf of the profile
     * @param absoluteFileName
     */
    void savePublicationWithAttachments(Profile profile, MultipartFile multipartFile, String absoluteFileName) {
        ZipOutputStream outputStream = new ZipOutputStream(new FileOutputStream(absoluteFileName))
        Map<String,File> fileMap = [:]
        String profileName = fixFileName(StringUtils.removeEnd(profile.getScientificName(), '.'))
        fileMap.putAll(attachmentService.collectAllAttachmentsIncludingOriginalNames(profile))
        makeAndSaveZipFile(multipartFile, profileName, fileMap, outputStream)
    }

    String fixFileName(String profileName) {
        Calendar cal = Calendar.getInstance()
        profileName + ' - ' + cal.getTime() + StorageExtension.PDF.extension
    }

    private static void makeAndSaveZipFile(MultipartFile multipartFile, String profileName, Map<String,File> fileMap, ZipOutputStream outputStream) {
        try {
            fileMap.each { file ->
                outputStream.putNextEntry(new ZipEntry(file.key))
                file.value.withInputStream
                        { inputStream ->
                            outputStream << inputStream
                        }
                outputStream.closeEntry()
            }
            outputStream.putNextEntry(new ZipEntry(profileName))
            outputStream << multipartFile.getInputStream()
            outputStream.closeEntry()
        } finally {
            outputStream?.flush()
            outputStream?.close()
        }
    }

    //Publications can be either a pdf or zip, only the publication knows what it is, publications
    //are only accessible via their parent profile
    private String determineFileExtension(String publicationid) {
        Profile profile = getProfileFromPubId(publicationid)
        List<Publication> publicationList = profile?.getPublications()
        Publication publication = publicationList?.find { item -> item.uuid.equals(publicationid) }
        String fileExtension = publication.getFileType().extension
        return fileExtension
    }

    Set<Publication> listPublications(String profileId) {
        checkArgument profileId

        Profile profile = Profile.findByUuid(profileId)

        profile?.publications
    }

    Attribute createAttribute(String profileId, Map data) {
        checkArgument profileId
        checkArgument data

        log.debug("Creating new attribute for profile ${profileId} with data ${data}")
        Profile profile = Profile.findByUuid(profileId)
        checkState profile

        List<Contributor> creators = []
        data.creators.each {
            creators << getOrCreateContributor(it)
        }

        List<Contributor> editors = []
        data.editors.each {
            editors << getOrCreateContributor(it)
        }

        // only add the current user as the creator if the attribute was not copied from another profile
        if (!data.original) {
            def contributor
            if (data.attributeTo) {
                contributor = getOrCreateContributor(data.attributeTo)
            } else {
                contributor = getOrCreateContributor(data.userDisplayName, data.userId)
            }
            creators << contributor
        }

        // if we're copying the attribute from another collection and the significant edit flag is set, then add the user as an editor
        if (data.original && data.significantEdit) {
            def contributor
            if (data.attributeTo) {
                contributor = getOrCreateContributor(data.attributeTo)
            } else {
                contributor = getOrCreateContributor(data.userDisplayName, data.userId)
            }
            editors << contributor
        }

        Term titleTerm = vocabService.getOrCreateTerm(data.title, profile.opus.attributeVocabUuid)

        Attribute attribute = new Attribute(
                uuid: UUID.randomUUID().toString(),
                title: titleTerm,
                text: data.text,
                numbers: data.numbers?.collect { Double.parseDouble(it.toString()) },
                numberRange: data.numberRange ? new NumberRange(data.numberRange) : null,
                constraintList: data.constraintList ?: null,
                source: data.source
        )
        attribute.creators = creators
        attribute.editors = editors

        if (data.original) {
            Attribute original = Attribute.findByUuid(data.original.uuid)
            attribute.original = original
        }

        if (profile.draft) {
            if (!profile.draft.attributes) {
                profile.draft.attributes = []
                profile.draft.markDirty('attributes')
            }
            profile.draft.attributes << attribute
        } else {
            attribute.profile = profile
            profile.addToAttributes(attribute)
        }

        profileOrDraft(profile).lastAttributeChange = "Added ${attribute.title.name}"

        boolean success = save profile
        if (!success) {
            attribute = null
        }

        attribute
    }

    Contributor getOrCreateContributor(String name, String userId = null) {
        Contributor contributor = userId ? Contributor.findByUserId(userId) : Contributor.findByName(name)
        if (!contributor) {
            contributor = new Contributor(userId: userId, name: name)
            contributor.save(flush: true)
        }
        contributor
    }

    boolean updateAttribute(String attributeId, String profileId, Map data) {
        checkArgument attributeId
        checkArgument profileId
        checkArgument data

        log.debug("Updating attribute ${attributeId}")

        Profile profile = Profile.findByUuid(profileId)
        checkState profile

        Attribute attribute
        if (profile.draft) {
            attribute = profile.draft.attributes.find { it.uuid == attributeId }
        } else {
            attribute = profile.attributes.find { it.uuid == attributeId }
        }
        checkState attribute

        if (data.title) {
            Term titleTerm = vocabService.getOrCreateTerm(data.title, profile.opus.attributeVocabUuid)
            attribute.title = titleTerm
        }
        attribute.text = data.text
        attribute.numbers = data.numbers != null ? data.numbers?.collect { Double.parseDouble(it?.toString()) } : null
        attribute.numberRange = data.numberRange != null ? new NumberRange(data.numberRange) : null
        attribute.constraintList = data.constraintList ?: null
        attribute.source = data.source

        def contributor
        if (data.attributeTo) {
            contributor = getOrCreateContributor(data.attributeTo)
        } else {
            contributor = getOrCreateContributor(data.userDisplayName, data.userId)
        }

        if (!attribute.editors) {
            attribute.editors = []
            attribute.markDirty('editors')
        }

        if (!attribute.editors.contains(contributor) && data.significantEdit) {
            attribute.editors << contributor
        }

        profileOrDraft(profile).lastAttributeChange = "Updated ${attribute.title.name} - ${Utils.cleanupText(attribute.text)}"

        save profile
    }

    boolean deleteAttribute(String attributeId, String profileId) {
        checkArgument attributeId
        checkArgument profileId

        Profile profile = Profile.findByUuid(profileId)
        checkState profile

        Attribute attr
        if (profile.draft) {
            attr = profile.draft.attributes.find { it.uuid == attributeId }
            profile.draft.attributes.remove(attr)
            profile.draft.lastAttributeChange = "Deleted ${attr.title.name} - ${Utils.cleanupText(attr.text)}"

            save profile
        } else {
            attr = profile.attributes.find { it.uuid == attributeId }
            checkState attr

            profile.attributes.remove(attr)

            profile.lastAttributeChange = "Deleted ${attr.title.name} - ${Utils.cleanupText(attr.text)}"

            save profile

            delete attr
        }
    }

    Profile getProfileFromPubId(String pubId) {
        List<Profile> profiles = Profile.withCriteria {
            eq("publications.uuid", pubId)
        };
        profiles.size() > 0 ? profiles.get(0) : null;
    }

    List<Attachment> saveAttachment(String profileId, Map metadata, MultipartFile file) {
        Profile profile = Profile.findByUuid(profileId)
        checkState profile

        Date createdDate = metadata.createdDate ? new SimpleDateFormat("yyyy-MM-dd").parse(metadata.createdDate) : null
        String attachmentType = metadata.type?.toString()?.toLowerCase()
        Map soundValidation = null
        boolean hasReplacementFile = file != null && !file.empty

        if (attachmentType == Attachment.TYPE_SOUND &&
            (!metadata.uuid || hasReplacementFile)) {

            soundValidation = attachmentService.validateSound(file)

            if (!soundValidation.valid) {
                throw new IllegalArgumentException(soundValidation.error as String)
            }

            if (!metadata.uuid) {
                metadata.filename = file.originalFilename
            }
        }

        if (metadata.uuid) {
            Attachment existing = profileOrDraft(profile).attachments.find { it.uuid == metadata.uuid }
            if (existing) {
                if (hasReplacementFile) {
                    if (existing.type != Attachment.TYPE_SOUND) {
                        throw new IllegalArgumentException("File replacement is only supported for sound attachments")
                    }

                    if (!soundValidation?.valid) {
                        throw new IllegalArgumentException("Invalid replacement sound file")
                    }

                    boolean isPublishedSound = profile.attachments?.any {
                        it.uuid == existing.uuid
                    }

                    String extension = soundValidation.extension as String

                    if (!profile.draft) {
                        String oldExtension = Utils.getFileExtension(existing.filename)

                        if (!TransactionSynchronizationManager.isSynchronizationActive() ||
                            !TransactionSynchronizationManager.isActualTransactionActive()) {
                            throw new IllegalStateException(
                                "An active transaction is required to replace published sound ${existing.uuid}"
                            )
                        }

                        Map replacement = attachmentService.replacePublishedSound(
                            profile.opus.uuid,
                            profile.uuid,
                            existing.uuid,
                            file,
                            extension
                        )

                        Map directSoundReplacement = [
                            attachmentId: existing.uuid,
                            oldExtension: oldExtension,
                            newExtension: extension,
                            destination: replacement.destination,
                            backup: replacement.backup,
                            destinationExisted: replacement.destinationExisted
                        ]

                        try {
                            registerPublishedSoundReplacementRecovery(profile, directSoundReplacement)
                        } catch (Exception registrationError) {
                            try {
                                restoreDirectPublishedSound(directSoundReplacement)
                            } catch (Exception restoreError) {
                                log.error(
                                    "Failed to restore published sound after callback registration failure",
                                    restoreError
                                )
                                registrationError.addSuppressed(restoreError)
                            }

                            throw registrationError
                        }

                    } else if (isPublishedSound) {
                        attachmentService.saveDraftSoundReplacement(
                            profile.opus.uuid,
                            profile.uuid,
                            existing.uuid,
                            file,
                            extension
                        )

                        attachmentService.deleteDraftSoundReplacements(
                            profile.opus.uuid,
                            profile.uuid,
                            existing.uuid,
                            extension
                        )

                    } else {
                        String oldExtension = Utils.getFileExtension(existing.filename)

                        attachmentService.replaceDraftOnlySound(
                            profile.opus.uuid,
                            profile.uuid,
                            existing.uuid,
                            file,
                            oldExtension,
                            extension
                        )
                    }

                    existing.filename = file.originalFilename
                    existing.contentType = soundValidation.contentType
                }
                existing.url = metadata.url
                existing.title = metadata.title
                existing.description = metadata.description
                existing.rights = metadata.rights
                existing.rightsHolder = metadata.rightsHolder
                existing.licence = metadata.licence
                existing.creator = metadata.creator
                existing.category = metadata.category
                existing.createdDate = createdDate
            }
        } else {
            Attachment newAttachment = new Attachment(uuid: UUID.randomUUID().toString(), url: metadata.url,
                    title: metadata.title, description: metadata.description, filename: metadata.filename,
                    contentType: soundValidation?.contentType ?: file?.contentType, rights: metadata.rights, createdDate: createdDate,
                    rightsHolder: metadata.rightsHolder, licence: metadata.licence, creator: metadata.creator,
                    category: metadata.category, type: attachmentType)
            if (file) {
                String extension = Utils.getFileExtension(file.originalFilename)
                attachmentService.saveAttachment(profile.opus.uuid, profile.uuid, newAttachment.uuid, file, extension)
            }
            profileOrDraft(profile).attachments << newAttachment
        }

        if (!save(profile)) {
            throw new IllegalStateException(
                "Failed to save attachment changes for profile ${profile.uuid}"
            )
        }

        profileOrDraft(profile).attachments
    }

    List<Attachment> deleteAttachment(String profileId, String attachmentId) {
        Profile profile = Profile.findByUuid(profileId)
        checkState profile

        boolean inDraftMode = profile.draft != null

        boolean isDraftOnlyAttachment = inDraftMode &&
            !profile.attachments?.any { it.uuid == attachmentId }

        Attachment attachment = profileOrDraft(profile).attachments?.find {
            it.uuid == attachmentId
        }

        if (attachment) {
            profileOrDraft(profile).attachments.remove(attachment)

            if (profileOrDraft(profile).primaryAudio == attachmentId) {
                profileOrDraft(profile).primaryAudio = null
            }

            // Preserve the existing non-draft deletion behaviour.
            if (!inDraftMode && attachment.filename) {
                attachmentService.deleteAttachment(
                    profile.opus.uuid,
                    profile.uuid,
                    attachment.uuid,
                    Utils.getFileExtension(attachment.filename)
                )
            }
        }

        if (!save(profile)) {
            throw new IllegalStateException(
                "Failed to delete attachment ${attachmentId} from profile ${profileId}"
            )
        }

        if (attachment && inDraftMode) {
            // A replacement is no longer needed once its draft attachment is deleted.
            if (attachment.type == Attachment.TYPE_SOUND) {
                try {
                    attachmentService.deleteDraftSoundReplacements(
                        profile.opus.uuid,
                        profile.uuid,
                        attachment.uuid
                    )
                } catch (IOException e) {
                    log.warn("Failed to clean up staged sound replacement ${attachment.uuid}", e)
                }
            }

            // New draft-only attachments have no published version to preserve.
            if (isDraftOnlyAttachment && attachment.filename) {
                attachmentService.deleteAttachment(
                    profile.opus.uuid,
                    profile.uuid,
                    attachment.uuid,
                    Utils.getFileExtension(attachment.filename)
                )
            }
        }

        profileOrDraft(profile).attachments
    }

    /**
     * Converts the domain object into a map of properties, including
     * dynamic properties.
     * @param document an Document instance
     * @param levelOfDetail list of features to include
     * @return map of properties
     */
    def documentToMap(document, levelOfDetail = []) {
        def mapOfProperties = document instanceof Document ? document.getProperty("dbo").toMap() : document
        def id = mapOfProperties["_id"].toString()
        mapOfProperties["id"] = id
        mapOfProperties.remove("_id")
        // construct document url based on the current configuration
        mapOfProperties.url = document.url
        mapOfProperties.findAll { k, v -> v != null }
    }

    /**
     * Creates a new Document object associated with the supplied file.
     * @param props the desired properties of the Document.
     */
    def createDocument(Profile originalProfile, props) {

        checkArgument originalProfile

        def profile = profileOrDraft(originalProfile)

        if(!profile.documents) {
            profile.documents = new ArrayList<Document>()
        }

        def d = new Document(documentId: UUID.randomUUID().toString())

        try {
            Map properties = new LinkedHashMap(props)
            properties.remove 'documentId'

            updateDocumentProperties(d, properties)
            profile.documents << d
            if (!save(originalProfile)) {
                Document.withSession { session -> session.clear() }
                def error = "Error creating document for ${props.filename} - Profile validation failed"
                return [status: 'error', error: error]
            }
            return [status: 'ok', documentId: d.documentId, url: d.url]
        } catch (Exception e) {
            // clear session to avoid exception when GORM tries to autoflush the changes
            e.printStackTrace()

            Document.withSession { session -> session.clear() }
            def error = "Error creating document for ${props.filename} - ${e.message}"
            log.error error
            return [status: 'error', error: error]
        }
    }

    def deleteDocument(String profileId, String documentId, boolean destroy = false) {

        checkArgument profileId
        checkArgument documentId

        Profile originalProfile = Profile.findByUuid(profileId)
        checkState originalProfile

        def profile = profileOrDraft(originalProfile)

        if (!profile.documents) {
            profile.documents = new ArrayList<Document>()
        }

        Document document = profile.documents.find {
            it.documentId == documentId
        }
        if (document) {
            try {
                profile.documents.remove(document)
                if (profile.primaryAudio == documentId) {
                    profile.primaryAudio = null
                }
                if (profile.primaryVideo == documentId) {
                    profile.primaryVideo = null
                }
                if (!save(originalProfile)) {
                    throw new IllegalStateException("Profile validation failed")
                }
                return [status: 'ok', documentId: document.documentId]
            } catch (Exception e) {
                Profile.withSession { session -> session.clear() }
                def error = "Error deleting document ${documentId} - ${e.message}"
                log.error error
                return [status: 'error', error: error]
            }
        } else {
            def error = "Error deleting document - no such id ${documentId}"
            log.error error
            return [status: 'error', error: error]
        }
    }


    /**
     * Updates all properties other than 'id' and converts date strings to BSON dates.
     *
     * Note that dates are assumed to be ISO8601 in UTC with no millisecs
     *
     * Booleans must be handled explicitly because the JSON string "false" will by truthy if just
     *  assigned to a boolean property.
     *
     * @param o the domain instance
     * @param props the properties to use
     */
    private updateDocumentProperties(o, props) {
        assert grailsApplication
        def domainDescriptor = grailsApplication.getArtefact(DomainClassArtefactHandler.TYPE,
                o.getClass().name)
        props.remove('id')
        props.remove('api_key')  // don't ever let this be stored in public data
        props.remove('lastUpdated') // in case we are loading from dumped data
        props.each { k, v ->
            log.debug "updating ${k} to ${v}"
            /*
             * Checks the domain for properties of type Date and converts them.
             * Expects dates as strings in the form 'yyyy-MM-ddThh:mm:ssZ'. As indicated by the 'Z' these must be
             * UTC time. They are converted to java dates by forcing a zero time offset so that local timezone is
             * not used. All conversions to and from local time are the responsibility of the service consumer.
             */
            if (v instanceof String && domainDescriptor.hasProperty(k) && domainDescriptor?.getPropertyType(k) == Date) {
                v = v ? parseDate(v) : null
            }
            if (v == "false") {
                v = false
            }
            if (v == "null") {
                v = null
            }
            o[k] = v
        }
    }

    static dateFormat = new SimpleDateFormat("yyyy-MM-dd'T'hh:mm:ssZ")

    private Date parseDate(String dateStr) {
        return dateFormat.parse(dateStr.replace("Z", "+0000"))
    }

    def listDocument(Profile originalProfile, boolean editMode = false) {

        checkArgument originalProfile

        def profile = editMode ? profileOrDraft(originalProfile) : originalProfile

        List<Document> documents = profile.documents ?: new ArrayList<Document>()

        [documents: documents.collect { documentToMap(it) }, count: documents.size()]
    }

    def setPrimaryMultimedia(Profile originalProfile, json) {

        checkArgument originalProfile

        def profile = profileOrDraft(originalProfile)

        String primaryAudio = json?.primaryAudio ?: null
        if (primaryAudio) {
            boolean externalAudioExists = profile.documents?.any {
                it.documentId == primaryAudio && it.type?.equalsIgnoreCase('audio')
            }
            boolean uploadedSoundExists = profile.attachments?.any {
                it.uuid == primaryAudio && it.type == Attachment.TYPE_SOUND
            }
            if (!externalAudioExists && !uploadedSoundExists) {
                throw new IllegalArgumentException("No audio document or uploaded sound exists with id ${primaryAudio}")
            }
        }

        profile.primaryAudio = primaryAudio
        profile.primaryVideo = json?.primaryVideo ?: null

        originalProfile.save(true)

        return !originalProfile.hasErrors()
    }

    def setStatus(Profile originalProfile, json) {
        checkArgument originalProfile
        checkArgument json?.status
        def profile = profileOrDraft(originalProfile)

        profile.profileStatus = json?.status

        save originalProfile

        return !originalProfile.hasErrors()
    }

    public String getProfileIdentifierForMapQuery(Object profile) {
        String query = ""
        if (profile.guid && profile.guid != "null") {
            query += "${"lsid:${profile.guid}"}"
        } else {
            query += profile.scientificName
        }
        query
    }
}
