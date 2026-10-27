"""Builds eval/datasets/golden.json: 50 hand-written questions over two open-source Java repositories,
each pinned to an exact commit, with the files that must be retrieved to answer them.

Run:  python eval/datasets/build_golden.py [path-to-extracted-repos-for-verification]
The optional argument points at a folder containing the extracted zipballs (pc/..., gson/...) and verifies that
every expected file really exists at the pinned commit.
"""
import json
import os
import pathlib
import sys

P = "src/main/java/org/springframework/samples/petclinic/"
G = "gson/src/main/java/com/google/gson/"

PETCLINIC = [
    ("How does the application search for owners by last name?",
     [P + "owner/OwnerController.java", P + "owner/OwnerRepository.java"],
     "OwnerController.processFindForm strips the last name and calls OwnerRepository.findByLastNameStartingWith with a Pageable (5 per page).", "locate"),
    ("What validation rules are applied when a new pet is added?",
     [P + "owner/PetValidator.java"],
     "PetValidator requires a name (max 30 chars), a type for new pets and a birth date; PetController registers it in initPetBinder.", "logic"),
    ("How does the app prevent an owner from having two pets with the same name?",
     [P + "owner/PetController.java"],
     "processCreationForm rejects the name as 'duplicate' if owner.getPet(name, true) already exists and maps DataIntegrityViolationException to the same error.", "logic"),
    ("Which fields are mandatory for an owner and what format must the telephone number have?",
     [P + "owner/Owner.java"],
     "address, city and telephone are @NotBlank; telephone must match the regex \\d{10} (exactly ten digits).", "model"),
    ("What date does a newly created visit get by default?",
     [P + "owner/Visit.java"],
     "The Visit constructor sets date to LocalDate.now().plusDays(1), i.e. tomorrow.", "model"),
    ("Which controller method handles submitting a new visit for a pet?",
     [P + "owner/VisitController.java"],
     "VisitController.processNewVisitForm handles POST /owners/{ownerId}/pets/{petId}/visits/new.", "locate"),
    ("How is the list of veterinarians paginated and how many vets are shown per page?",
     [P + "vet/VetController.java"],
     "VetController.findPaginated uses PageRequest.of(page - 1, 5): five vets per page.", "logic"),
    ("How is the list of vets cached?",
     [P + "vet/VetRepository.java", P + "system/CacheConfiguration.java"],
     "VetRepository.findAll is annotated @Cacheable(\"vets\"); CacheConfiguration enables caching and creates the 'vets' JCache cache.", "config"),
    ("Which URL deliberately throws an exception to demonstrate error handling?",
     [P + "system/CrashController.java"],
     "CrashController maps GET /oups and throws a RuntimeException.", "locate"),
    ("How can a user switch the user interface language?",
     [P + "system/WebConfiguration.java"],
     "WebConfiguration registers a LocaleChangeInterceptor on the 'lang' parameter and a SessionLocaleResolver defaulting to English.", "config"),
    ("Which database does the application use by default and how is the schema loaded?",
     ["src/main/resources/application.properties"],
     "database=h2; spring.sql.init schema/data locations point to db/${database}/schema.sql and data.sql.", "config"),
    ("How do I configure the application to use MySQL instead of H2?",
     ["src/main/resources/application-mysql.properties"],
     "Activate the mysql profile; application-mysql.properties sets database=mysql and the MySQL datasource settings.", "config"),
    ("How are pet types converted from the form text into PetType objects?",
     [P + "owner/PetTypeFormatter.java"],
     "PetTypeFormatter.parse returns the pet type whose name equals the text, otherwise throws ParseException.", "logic"),
    ("Which fields do owners and vets inherit from a common person class?",
     [P + "model/Person.java"],
     "Person defines firstName and lastName (@NotBlank, max 30) and extends BaseEntity.", "model"),
    ("How does an entity know whether it has not been saved yet?",
     [P + "model/BaseEntity.java"],
     "BaseEntity.isNew() returns true when the generated id is null.", "model"),
    ("What stops a malicious form submission from overwriting the entity id?",
     [P + "owner/OwnerController.java", P + "owner/PetController.java"],
     "@InitBinder methods call dataBinder.setDisallowedFields(\"id\", \"*.id\").", "security"),
    ("How are a vet's specialties stored and returned in sorted order?",
     [P + "vet/Vet.java"],
     "Vet has an EAGER @ManyToMany Set<Specialty> via vet_specialties; getSpecialties sorts them by name.", "model"),
    ("What happens when a request refers to an owner id that does not exist?",
     [P + "owner/OwnerController.java"],
     "findOwner throws IllegalArgumentException('Owner not found with id ...').", "errors"),
    ("Where are the owners and pets tables defined for the default H2 database?",
     ["src/main/resources/db/h2/schema.sql"],
     "db/h2/schema.sql creates the owners, pets, types, visits, vets and specialties tables.", "config"),
    ("How are the visits of a pet loaded and in what order?",
     [P + "owner/Pet.java"],
     "Pet has an EAGER @OneToMany Set<Visit> joined on pet_id with @OrderBy(\"date ASC\").", "model"),
    ("How is the list of vets exposed as JSON or XML for API clients?",
     [P + "vet/VetController.java", P + "vet/Vets.java"],
     "GET /vets returns a @ResponseBody Vets wrapper filled from vetRepository.findAll().", "api"),
    ("Which resources and classes are registered as runtime hints for native images?",
     [P + "PetClinicRuntimeHints.java"],
     "PetClinicRuntimeHints registers db/*, db/*/*, messages/* and mysql-default-conf resources and serialization for BaseEntity, Person and Vet.", "config"),
    ("How is a pet's birth date validated so it cannot be in the future?",
     [P + "owner/PetController.java"],
     "processCreationForm/processUpdateForm reject birthDate with typeMismatch.birthDate if it is after LocalDate.now().", "logic"),
    ("Where is the sample data with the demo owners inserted for H2?",
     ["src/main/resources/db/h2/data.sql"],
     "db/h2/data.sql inserts vets, specialties, types, owners, pets and visits.", "config"),
    ("How are pet types listed and in which order?",
     [P + "owner/PetTypeRepository.java"],
     "PetTypeRepository.findPetTypes uses the JPQL query SELECT ptype FROM PetType ptype ORDER BY ptype.name.", "locate"),
]

GSON = [
    ("How does Gson cache type adapters and handle recursive types while creating them?",
     [G + "Gson.java"],
     "getAdapter checks a ConcurrentMap typeTokenCache and a ThreadLocal map of in-progress calls; recursion is resolved with a FutureTypeAdapter proxy.", "internals"),
    ("Which strictness modes does Gson support when parsing JSON?",
     [G + "Strictness.java"],
     "Strictness has LENIENT, LEGACY_STRICT and STRICT.", "api"),
    ("How can I control how JSON numbers are deserialized into Object or Number fields?",
     [G + "ToNumberPolicy.java"],
     "ToNumberPolicy offers DOUBLE, LAZILY_PARSED_NUMBER, LONG_OR_DOUBLE and BIG_DECIMAL.", "api"),
    ("How do I serialize long values as JSON strings instead of numbers?",
     [G + "LongSerializationPolicy.java"],
     "Use LongSerializationPolicy.STRING via GsonBuilder.setLongSerializationPolicy; DEFAULT writes numbers.", "api"),
    ("Which field modifiers are excluded from serialization by default?",
     [G + "internal/Excluder.java"],
     "Excluder's default modifiers are Modifier.TRANSIENT | Modifier.STATIC.", "internals"),
    ("How does Gson support API versioning with the @Since and @Until annotations?",
     [G + "internal/Excluder.java", G + "annotations/Since.java"],
     "Excluder.isValidVersion compares the configured version (GsonBuilder.setVersion) with @Since/@Until on fields and classes.", "api"),
    ("How does Gson instantiate classes that have no no-args constructor?",
     [G + "internal/ConstructorConstructor.java", G + "internal/UnsafeAllocator.java"],
     "ConstructorConstructor falls back to newUnsafeAllocator, which allocates the instance with UnsafeAllocator without calling a constructor.", "internals"),
    ("What is the default maximum nesting depth accepted by JsonReader and can it be changed?",
     [G + "stream/JsonReader.java"],
     "DEFAULT_NESTING_LIMIT is 255; setNestingLimit(int) changes it.", "security"),
    ("How does Gson protect against extremely long numbers when parsing BigDecimal or BigInteger?",
     [G + "internal/NumberLimits.java"],
     "NumberLimits rejects number strings longer than MAX_NUMBER_STRING_LENGTH (10,000 characters).", "security"),
    ("Why does JsonObject keep its members in insertion order?",
     [G + "JsonObject.java", G + "internal/LinkedTreeMap.java"],
     "JsonObject stores members in a LinkedTreeMap, a tree map with a linked list that preserves insertion order.", "internals"),
    ("How do I create a TypeToken for a parameterized type such as Map<String, Integer> at runtime?",
     [G + "reflect/TypeToken.java"],
     "Use TypeToken.getParameterized(Map.class, String.class, Integer.class).", "api"),
    ("How can enum constants be given custom names in JSON?",
     [G + "internal/bind/EnumTypeAdapter.java", G + "annotations/SerializedName.java"],
     "EnumTypeAdapter reads @SerializedName (and alternate names) on each enum constant.", "api"),
    ("Why does Gson escape characters like < and > in JSON output and how can I turn that off?",
     [G + "stream/JsonWriter.java", G + "GsonBuilder.java"],
     "JsonWriter uses HTML_SAFE_REPLACEMENT_CHARS when htmlSafe is on; GsonBuilder.disableHtmlEscaping() turns it off.", "api"),
    ("How are maps with complex (non-string) keys serialized?",
     [G + "internal/bind/MapTypeAdapterFactory.java"],
     "With complexMapKeySerialization, maps whose keys serialize to objects/arrays are written as arrays of [key, value] pairs; otherwise keys use their string form.", "internals"),
    ("How do the FieldNamingPolicy options translate Java field names?",
     [G + "FieldNamingPolicy.java"],
     "Policies such as UPPER_CAMEL_CASE and LOWER_CASE_WITH_UNDERSCORES use the upperCaseFirstLetter and separateCamelCase helpers.", "api"),
    ("How does Gson parse ISO 8601 date strings?",
     [G + "internal/bind/util/ISO8601Utils.java", G + "internal/bind/DefaultDateTypeAdapter.java"],
     "DefaultDateTypeAdapter tries its date formats and falls back to ISO8601Utils.parse.", "internals"),
    ("Which built-in reflection access filters can block reflection on platform classes?",
     [G + "ReflectionAccessFilter.java"],
     "BLOCK_INACCESSIBLE_JAVA, BLOCK_ALL_JAVA, BLOCK_ALL_ANDROID and BLOCK_ALL_PLATFORM.", "security"),
    ("How do I parse a JSON string into a JsonElement tree?",
     [G + "JsonParser.java"],
     "Use JsonParser.parseString(json), or parseReader for a Reader/JsonReader.", "api"),
    ("What error does Gson raise when a class declares two fields with the same JSON name?",
     [G + "internal/bind/ReflectiveTypeAdapterFactory.java"],
     "ReflectiveTypeAdapterFactory throws IllegalArgumentException 'Class ... declares multiple JSON fields named ...'.", "errors"),
    ("Why do I get the error 'TypeToken must be created with a type argument'?",
     [G + "reflect/TypeToken.java", "Troubleshooting.md"],
     "The TypeToken subclass has no type argument (raw usage or generic signature removed by R8/ProGuard); Troubleshooting.md explains the fix.", "errors"),
    ("Why is an integral JSON number deserialized as a double when the target type is Object?",
     ["Troubleshooting.md", G + "internal/bind/ObjectTypeAdapter.java"],
     "ObjectTypeAdapter uses ToNumberPolicy.DOUBLE by default; use setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE).", "errors"),
    ("How does the @JsonAdapter annotation select a custom type adapter?",
     [G + "internal/bind/JsonAdapterAnnotationTypeAdapterFactory.java"],
     "JsonAdapterAnnotationTypeAdapterFactory instantiates the TypeAdapter, TypeAdapterFactory, JsonSerializer or JsonDeserializer referenced by @JsonAdapter.", "internals"),
    ("How can Gson read a JsonElement tree through the streaming JsonReader API?",
     [G + "internal/bind/JsonTreeReader.java"],
     "JsonTreeReader is a JsonReader that walks a JsonElement tree using a stack.", "internals"),
    ("How do I make Gson include fields with null values in the JSON output?",
     [G + "GsonBuilder.java"],
     "Call GsonBuilder.serializeNulls(); by default null fields are omitted.", "api"),
    ("How are troubleshooting links added to Gson's exception messages?",
     [G + "internal/TroubleshootingGuide.java"],
     "TroubleshootingGuide.createUrl(id) builds a link to Troubleshooting.md with the given anchor.", "internals"),
]


def build():
    """Interleaves the two repositories so --subset and --sample always cover both."""
    examples = []
    for i, ((pq, pf, pa, pc), (gq, gf, ga, gc)) in enumerate(zip(PETCLINIC, GSON), 1):
        examples.append(dict(id=f"pc-{i:02d}", repo="spring-projects/spring-petclinic", question=pq,
                             expectedFiles=pf, referenceAnswer=pa, category=pc))
        examples.append(dict(id=f"gs-{i:02d}", repo="google/gson", question=gq,
                             expectedFiles=gf, referenceAnswer=ga, category=gc))
    return dict(
        version=1,
        description="CodeMentor AI golden set: 50 questions over two open-source Java repositories pinned to exact "
                    "commits. expectedFiles are the files a retriever must surface to answer the question.",
        repos=[
            dict(slug="spring-projects/spring-petclinic", url="https://github.com/spring-projects/spring-petclinic",
                 ref="500158f732419217507c7656904b8e6aa1bcc0d6"),
            dict(slug="google/gson", url="https://github.com/google/gson",
                 ref="57731049da3e415be3d5d34db1ca3b80f3c73810"),
        ],
        examples=examples)


def verify(dataset, extracted_root):
    """Checks that every expected file exists in the extracted repositories."""
    roots = {"spring-projects/spring-petclinic": "pc", "google/gson": "gson"}
    missing = []
    for e in dataset["examples"]:
        base = pathlib.Path(extracted_root) / roots[e["repo"]]
        top = next(base.iterdir())  # GitHub zipballs have one top-level folder
        for f in e["expectedFiles"]:
            if not (top / f).exists():
                missing.append((e["id"], f))
    return missing


if __name__ == "__main__":
    data = build()
    out = pathlib.Path(__file__).with_name("golden.json")
    out.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {len(data['examples'])} examples to {out}")
    if len(sys.argv) > 1:
        problems = verify(data, sys.argv[1])
        print("missing expected files:", problems)
        sys.exit(1 if problems else 0)
