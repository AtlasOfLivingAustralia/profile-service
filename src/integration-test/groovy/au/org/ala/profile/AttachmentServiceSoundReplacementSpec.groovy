
package au.org.ala.profile

import org.springframework.transaction.PlatformTransactionManager
import grails.testing.mixin.integration.Integration
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.mock.web.MockMultipartFile
import org.springframework.web.multipart.MultipartFile
import spock.lang.Specification

import java.nio.file.Files

@Integration
class AttachmentServiceSoundReplacementSpec extends Specification {

    @Autowired
    AttachmentService attachmentService

    @Autowired
    ProfileService profileService

    @Autowired
    PlatformTransactionManager transactionManager

    File testDirectory
    def originalDirectory

    def setup() {
        testDirectory = Files.createTempDirectory(
            "sound-replacement-test-"
        ).toFile()

        originalDirectory =
            attachmentService.grailsApplication.config.attachments.directory

        attachmentService.grailsApplication.config.attachments.directory =
            testDirectory.absolutePath
    }

    def "should replace MP3 with WAV while retaining original until commit"() {
        given:
        String opusId = "test-opus"
        String profileId = "test-profile"
        String soundId = "sound-1234"

        File original = new File(
            attachmentService.getPath(
                opusId, profileId, soundId, "mp3"
            )
        )

        original.parentFile.mkdirs()
        original.bytes = "original MP3".bytes

        MockMultipartFile replacement = new MockMultipartFile(
            "file",
            "replacement.wav",
            "audio/wav",
            "replacement WAV".bytes
        )

        when:
        Map result = attachmentService.replacePublishedSound(
            opusId,
            profileId,
            soundId,
            replacement,
            "wav"
        )

        then:
        result.destination.exists()
        new String(result.destination.bytes) == "replacement WAV"

        // The original remains available until transaction commit.
        original.exists()
        new String(original.bytes) == "original MP3"

        result.destinationExisted == false
        result.backup == null
    }

    def "should preserve original sound when replacement upload fails"() {
        given:
        String opusId = "test-opus"
        String profileId = "test-profile"
        String soundId = "sound-1234"

        File original = new File(
            attachmentService.getPath(
                opusId, profileId, soundId, "mp3"
            )
        )

        original.parentFile.mkdirs()
        original.bytes = "original MP3".bytes

        MultipartFile replacement = Mock(MultipartFile)

        replacement.transferTo(_ as File) >> {
            throw new IOException("Simulated upload failure")
        }

        when:
        attachmentService.replacePublishedSound(
            opusId,
            profileId,
            soundId,
            replacement,
            "mp3"
        )

        then:
        def error = thrown(IOException)
        error.message == "Simulated upload failure"

        original.exists()
        new String(original.bytes) == "original MP3"
    }



    def "should restore original published MP3 after replacement"() {
        given:
        String opusId = "test-opus"
        String profileId = "test-profile"
        String soundId = "rollback-sound-1234"

        File original = new File(
            attachmentService.getPath(
                opusId, profileId, soundId, "mp3"
            )
        )

        original.parentFile.mkdirs()
        original.text = "original MP3 recording"

        MockMultipartFile replacement = new MockMultipartFile(
            "file",
            "replacement.mp3",
            "audio/mpeg",
            "replacement MP3 recording".bytes
        )

        when:
        Map result = attachmentService.replacePublishedSound(
            opusId, profileId, soundId, replacement, "mp3"
        )

        then:
        original.text == "replacement MP3 recording"
        result.backup != null
        result.backup.exists()
        result.destinationExisted == true

        when:
        // Exercise the restoration helper used by the rollback callback.
        def restoreMethod = ProfileService.getDeclaredMethod(
            "restoreDirectPublishedSound",
            Map
        )
        restoreMethod.accessible = true

        restoreMethod.invoke(
            profileService,
            [
                attachmentId: soundId,
                destination: result.destination,
                backup: result.backup,
                destinationExisted: result.destinationExisted
            ]
        )

        then:
        original.exists()
        original.text == "original MP3 recording"
        !result.backup.exists()
    }

}
