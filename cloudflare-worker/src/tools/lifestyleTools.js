import { coerceOptionalNumber, coerceOptionalString } from "../utils.js";
import {
  extractIndianLocationFromText,
  FOOD_LOCATION_REQUIRED_REPLY,
  parseIndianLocation
} from "../preferenceStore.js";

const ALLERGEN_SYNONYMS = {
  peanut: ["peanut", "peanuts", "groundnut", "groundnuts", "moongphali", "verkadalai"],
  dairy: ["milk", "dairy", "curd", "yogurt", "yoghurt", "paneer", "ghee", "butter", "cream", "cheese", "buttermilk", "lassi", "payasam", "kheer", "malai", "chhena"],
  milk: ["milk", "dairy", "curd", "yogurt", "paneer", "ghee", "butter", "cream", "cheese", "buttermilk", "lassi", "kheer", "malai"],
  egg: ["egg", "eggs", "anda", "omelette", "bhurji", "appam with egg"],
  gluten: ["wheat", "atta", "maida", "roti", "chapati", "paratha", "parotta", "naan", "kulcha", "bread", "dalia", "rava", "semolina", "sooji", "upma", "poori", "bhatura", "samosa", "noodles"],
  wheat: ["wheat", "atta", "maida", "roti", "chapati", "paratha", "parotta", "naan", "kulcha", "bread", "dalia", "rava", "semolina", "sooji", "upma", "poori"],
  nut: ["nut", "nuts", "almond", "cashew", "pistachio", "walnut", "peanut", "groundnut", "badam", "kaju"],
  cashew: ["cashew", "cashews", "kaju"],
  almond: ["almond", "almonds", "badam"],
  soy: ["soy", "soya", "soybean", "tofu", "soy sauce"],
  sesame: ["sesame", "til", "gingelly", "tahini"],
  fish: ["fish", "meen", "machher", "hilsa", "surmai", "pomfret", "sardine", "karimeen", "seafood"],
  seafood: ["fish", "prawn", "prawns", "shrimp", "crab", "seafood", "meen", "karimeen"],
  prawn: ["prawn", "prawns", "shrimp", "seafood"],
  shellfish: ["prawn", "prawns", "shrimp", "crab", "lobster", "shellfish"],
  coconut: ["coconut", "thenga", "nariyal"],
  mustard: ["mustard", "sarson", "rai", "kasundi"],
  mushroom: ["mushroom", "mushrooms"],
  onion: ["onion", "onions", "pyaz"],
  garlic: ["garlic", "lahsun"]
};

const REGIONAL_CUISINE_CATALOG = {
  "Tamil Nadu": {
    breakfast: [
      { name: "Idli with sambar and coconut chutney", diet: "vegetarian", budget: "low", ingredients: ["rice", "urad dal", "toor dal", "tamarind", "coconut", "mustard"], recipe: "Steam fermented rice-urad batter in idli moulds; serve with toor dal vegetable sambar and ground coconut-green chilli chutney." },
      { name: "Crispy dosa with tomato-onion chutney", diet: "vegetarian", budget: "low", ingredients: ["rice", "urad dal", "tomato", "onion"], recipe: "Spread fermented batter thin on a hot tawa with a drop of oil until crisp; pair with spiced tomato-onion chutney." },
      { name: "Ven pongal with medu vada", diet: "vegetarian", budget: "low", ingredients: ["rice", "moong dal", "ghee", "pepper", "cumin", "cashew", "urad dal"], recipe: "Simmer rice and roasted moong dal until soft, temper with ghee, black pepper, cumin, and curry leaves." },
      { name: "Kuzhi paniyaram with mint chutney", diet: "vegetarian", budget: "low", ingredients: ["rice", "urad dal", "onion", "mustard", "mint"], recipe: "Temper dosa batter with sautéed onion and mustard seeds, and cook in a paniyaram pan until golden." },
      { name: "Ragi semiya or ragi dosa with chutney", diet: "vegan", budget: "low", ingredients: ["ragi", "rice", "onion", "green chilli", "coconut"], recipe: "Mix finger millet flour with rice flour, chopped onion, and water into a thin batter; roast on a tawa." },
      { name: "Egg dosa with pepper-onion masala", diet: "non-vegetarian", budget: "low", ingredients: ["rice", "urad dal", "egg", "onion", "black pepper"], recipe: "Spread dosa batter, crack an egg on top with cracked black pepper and chopped onions, and fold crisp." }
    ],
    lunch: [
      { name: "South Indian meals with rice, arachuvitta sambar, rasam, poriyal, and curd", diet: "vegetarian", budget: "low", ingredients: ["rice", "toor dal", "vegetables", "tamarind", "coconut", "curd"], recipe: "Serve steamed rice with freshly ground coconut-spice sambar, pepper-garlic rasam, stir-fried vegetable poriyal, and curd." },
      { name: "Bisi bele / Sambar sadam with potato roast", diet: "vegetarian", budget: "low", ingredients: ["rice", "toor dal", "mixed vegetables", "potato", "ghee"], recipe: "Cook rice and toor dal together with sambar powder, tamarind, and seasonal vegetables; serve with crisp spiced potato fry." },
      { name: "Lemon rice or tamarind rice with sundal", diet: "vegan", budget: "low", ingredients: ["rice", "lemon", "chickpeas", "mustard", "peanut", "curry leaves"], recipe: "Toss cooled steamed rice in turmeric-lemon-mustard tempering and serve alongside protein-rich boiled chickpea sundal." },
      { name: "Chettinad chicken curry with steamed rice and rasam", diet: "non-vegetarian", budget: "medium", ingredients: ["chicken", "rice", "pepper", "fennel", "tomato", "onion", "coconut"], recipe: "Simmer chicken in freshly roasted Chettinad spices (pepper, fennel, coriander, star anise) and serve with rice." },
      { name: "Madurai kari dosa or fish kuzhambu with rice", diet: "non-vegetarian", budget: "medium", ingredients: ["fish", "rice", "tamarind", "tomato", "onion", "garlic"], recipe: "Simmer coastal fish steaks in tangy tamarind-garlic-shallot gravy and serve over hot steamed rice." }
    ],
    dinner: [
      { name: "Idiyappam with vegetable kurma", diet: "vegetarian", budget: "low", ingredients: ["rice flour", "coconut", "mixed vegetables", "cashew"], recipe: "Steam rice-flour string hoppers and serve with mild spiced coconut-vegetable kurma." },
      { name: "Chapati with Tamil-style vegetable or chickpea salna", diet: "vegan", budget: "low", ingredients: ["wheat", "chickpeas", "tomato", "onion", "fennel", "coconut"], recipe: "Pair soft whole-wheat chapatis with aromatic fennel-tomato-coconut salna." },
      { name: "Adai with avial", diet: "vegetarian", budget: "low", ingredients: ["rice", "toor dal", "chana dal", "coconut", "curd", "mixed vegetables"], recipe: "Grind soaked mixed lentils and rice into crisp protein-rich adai crepes; serve with coconut-curd vegetable avial." },
      { name: "Pesarattu / Moong dal dosa with ginger chutney", diet: "vegan", budget: "low", ingredients: ["moong dal", "ginger", "green chilli", "onion"], recipe: "Blend soaked green gram with ginger and cumin, spread crisp on a tawa, and serve hot." },
      { name: "Chicken kothu parotta or grilled pepper chicken with chapati", diet: "non-vegetarian", budget: "medium", ingredients: ["wheat", "maida", "chicken", "egg", "onion", "tomato", "pepper"], recipe: "Sauté shredded flatbread or serve chapati alongside pepper-garlic chicken roast and onion raita." }
    ],
    snack: [
      { name: "Masala sundal (boiled chana with grated coconut)", diet: "vegan", budget: "low", ingredients: ["chickpeas", "coconut", "mustard", "curry leaves"], recipe: "Boil black or white chana and toss with mustard tempering and fresh grated coconut." },
      { name: "Onion bajji or vazhaipoo vadai with filter coffee", diet: "vegetarian", budget: "low", ingredients: ["besan", "chana dal", "onion", "milk", "coffee"], recipe: "Crisp spiced lentil vadas or gram-flour fritters paired with hot milk or black filter coffee." }
    ]
  },
  "Kerala": {
    breakfast: [
      { name: "Appam with vegetable stew", diet: "vegan", budget: "low", ingredients: ["rice", "coconut", "potato", "carrot", "peas", "cardamom"], recipe: "Cook fermented rice-coconut batter in an appachatti for lacy edges and serve with creamy coconut-milk vegetable stew." },
      { name: "Puttu with kadala curry", diet: "vegan", budget: "low", ingredients: ["rice flour", "coconut", "black chickpeas", "onion", "mustard"], recipe: "Steam layered rice flour and grated coconut in a puttu maker; serve with spiced roasted-coconut black chana curry." },
      { name: "Idiyappam with egg roast", diet: "non-vegetarian", budget: "low", ingredients: ["rice flour", "egg", "onion", "tomato", "pepper"], recipe: "Steam soft string hoppers and serve with caramelized onion-tomato masala egg roast." }
    ],
    lunch: [
      { name: "Kerala matta rice with avial, thoran, sambar, and moru curry", diet: "vegetarian", budget: "low", ingredients: ["matta rice", "mixed vegetables", "coconut", "curd", "toor dal"], recipe: "Serve wholesome red matta rice with coconut-turmeric vegetable thoran, avial, sambar, and spiced buttermilk curry." },
      { name: "Kerala fish curry (meen molee or Malabar curry) with rice", diet: "non-vegetarian", budget: "medium", ingredients: ["fish", "rice", "coconut", "kudampuli", "ginger", "garlic"], recipe: "Simmer fish in tangy Malabar kudampuli or mild coconut-milk molee sauce and serve with steamed rice." }
    ],
    dinner: [
      { name: "Pathiri or chapati with Malabar vegetable kurma", diet: "vegan", budget: "low", ingredients: ["rice flour", "wheat", "coconut", "mixed vegetables"], recipe: "Prepare thin soft rice pathiris or wheat chapatis and pair with fragrant coconut-spiced vegetable kurma." },
      { name: "Dosa with sambar and chammanthi", diet: "vegan", budget: "low", ingredients: ["rice", "urad dal", "coconut", "shallots", "tamarind"], recipe: "Serve crisp dosas with ground red-chilli coconut chammanthi and light vegetable sambar." },
      { name: "Appam with Kerala chicken stew", diet: "non-vegetarian", budget: "medium", ingredients: ["rice", "coconut", "chicken", "potato", "pepper", "cardamom"], recipe: "Slow-simmer chicken and potatoes in fragrant whole-spice coconut milk stew; serve with soft appams." }
    ],
    snack: [
      { name: "Pazham pori (banana fritters) or steamed ethapazham", diet: "vegan", budget: "low", ingredients: ["banana", "rice flour", "maida", "turmeric"], recipe: "Steam ripe Kerala Nendran bananas for a healthy snack or lightly crisp-fry in turmeric batter." },
      { name: "Parippu vada (spiced lentil fritters)", diet: "vegan", budget: "low", ingredients: ["chana dal", "onion", "ginger", "curry leaves"], recipe: "Coarsely grind soaked chana dal with ginger, shallots, and curry leaves and crisp-fry." }
    ]
  },
  "Karnataka": {
    breakfast: [
      { name: "Masala dosa or set dosa with sagu and coconut chutney", diet: "vegetarian", budget: "low", ingredients: ["rice", "urad dal", "potato", "onion", "coconut"], recipe: "Pair crisp or fluffy dosas with spiced potato palya or mixed-vegetable sagu and coconut chutney." },
      { name: "Ragi mudde / Akki rotti with chutney", diet: "vegan", budget: "low", ingredients: ["rice flour", "ragi", "onion", "dill", "green chilli", "coconut"], recipe: "Pat spiced rice-flour dough mixed with grated carrot, dill, and onion onto a griddle and roast until crisp." },
      { name: "Idli vada with Udupi sambar", diet: "vegetarian", budget: "low", ingredients: ["rice", "urad dal", "toor dal", "jaggery", "coconut"], recipe: "Serve soft steamed idlis and crisp medu vada with mildly sweet-spiced Udupi sambar." }
    ],
    lunch: [
      { name: "Bisi bele bath with vegetable raita and boondi", diet: "vegetarian", budget: "low", ingredients: ["rice", "toor dal", "mixed vegetables", "tamarind", "ghee", "curd"], recipe: "Simmer rice, dal, and vegetables with roasted Bisi Bele Bath spice paste; top with raita." },
      { name: "Jolada rotti with ennegai (stuffed brinjal) and dal", diet: "vegan", budget: "low", ingredients: ["jowar", "brinjal", "peanut", "sesame", "toor dal"], recipe: "Serve gluten-free sorghum flatbreads with spiced peanut-sesame brinjal curry and lentil dal." },
      { name: "Kori rotti or Mangalorean chicken curry with boiled rice", diet: "non-vegetarian", budget: "medium", ingredients: ["chicken", "rice", "coconut", "byadagi chilli", "tamarind"], recipe: "Simmer chicken in roasted Byadagi chilli-coconut masala and serve with rice." }
    ],
    dinner: [
      { name: "Neer dosa with vegetable kurma or coconut chutney", diet: "vegan", budget: "low", ingredients: ["rice", "coconut", "mixed vegetables"], recipe: "Grind soaked rice thin with water, pour lacy crepes onto a hot pan, and pair with coconut chutney or kurma." },
      { name: "Chapati with North Karnataka mixed-lentil usal and palya", diet: "vegan", budget: "low", ingredients: ["wheat", "sprouts", "onion", "tomato", "greens"], recipe: "Sauté sprouted pulses with garlic and spices and serve with whole-wheat chapatis and greens palya." }
    ],
    snack: [
      { name: "Maddur vada or boiled peanut masala", diet: "vegan", budget: "low", ingredients: ["rice flour", "rava", "maida", "onion", "peanut"], recipe: "Crisp spiced onion patties or boiled peanuts tossed with lemon, tomato, and coriander." }
    ]
  },
  "Andhra Pradesh": {
    breakfast: [
      { name: "Pesarattu with allam (ginger) chutney", diet: "vegan", budget: "low", ingredients: ["moong dal", "rice", "ginger", "onion", "green chilli"], recipe: "Blend soaked whole green moong into thin crepes with chopped onions and serve with tangy ginger-tamarind chutney." },
      { name: "Rava idli or punugulu with peanut-coconut chutney", diet: "vegetarian", budget: "low", ingredients: ["rava", "curd", "rice", "urad dal", "peanut", "coconut"], recipe: "Steam seasoned semolina idlis and pair with creamy roasted peanut chutney." }
    ],
    lunch: [
      { name: "Andhra pappu (dal) with gongura or gutti vankaya, rice, and rasam", diet: "vegan", budget: "low", ingredients: ["rice", "toor dal", "brinjal", "tamarind", "peanut", "sesame"], recipe: "Serve steamed rice with tangy tomato-spinach dal, stuffed brinjal curry, and pepper rasam." },
      { name: "Hyderabadi / Vijayawada chicken biryani with mirchi ka salan", diet: "non-vegetarian", budget: "medium", ingredients: ["basmati rice", "chicken", "curd", "onion", "mint", "peanut", "sesame"], recipe: "Layer marinated spiced chicken with fragrant long-grain rice and slow-cook on dum; serve with raita." }
    ],
    dinner: [
      { name: "Jowar roti or chapati with ridge gourd (beerakaya) dal and stir-fry", diet: "vegan", budget: "low", ingredients: ["jowar", "wheat", "ridge gourd", "moong dal", "cumin"], recipe: "Pair light millet or wheat rotis with mild ridge-gourd moong dal and stir-fried vegetables." },
      { name: "Dosa with spicy karam podi and vegetable curry", diet: "vegan", budget: "low", ingredients: ["rice", "urad dal", "chana dal", "red chilli", "garlic"], recipe: "Spread crisp dosas dusted with roasted lentil karam podi and serve with chutney." }
    ],
    snack: [
      { name: "Puffed rice muntha masala with roasted chana", diet: "vegan", budget: "low", ingredients: ["puffed rice", "onion", "tomato", "lemon", "peanut", "chana"], recipe: "Toss crisp puffed rice with chopped onion, tomato, coriander, lemon juice, and roasted gram." }
    ]
  },
  "Telangana": {
    breakfast: [
      { name: "Sarva pindi or pesarattu with ginger chutney", diet: "vegan", budget: "low", ingredients: ["rice flour", "chana dal", "peanut", "sesame", "moong dal"], recipe: "Press spiced rice-flour dough studded with chana dal and sesame into a pan and crisp slowly." },
      { name: "Idli or dosa with roasted chana dal chutney", diet: "vegan", budget: "low", ingredients: ["rice", "urad dal", "chana dal", "green chilli"], recipe: "Steam soft idlis and serve with roasted Bengal gram and garlic chutney." }
    ],
    lunch: [
      { name: "Steamed rice with baghara baingan, pappu charu, and vegetable fry", diet: "vegan", budget: "low", ingredients: ["rice", "toor dal", "brinjal", "tamarind", "peanut", "sesame", "coconut"], recipe: "Serve tangy dal-tamarind pappu charu with spiced baby brinjal curry and rice." },
      { name: "Hyderabadi chicken or mutton biryani with raita", diet: "non-vegetarian", budget: "medium", ingredients: ["basmati rice", "chicken", "curd", "saffron", "mint", "onion"], recipe: "Dum-cook saffron basmati rice over spiced yogurt-marinated chicken and serve with cucumber raita." }
    ],
    dinner: [
      { name: "Jowar rotte with leafy greens pappu or brinjal curry", diet: "vegan", budget: "low", ingredients: ["jowar", "spinach", "toor dal", "garlic"], recipe: "Serve warm sorghum rotis with iron-rich palakura dal." },
      { name: "Chapati with chicken roast or paneer masala", diet: "non-vegetarian", budget: "medium", ingredients: ["wheat", "chicken", "paneer", "tomato", "onion"], recipe: "Pair soft chapatis with pepper chicken fry or tomato-onion masala." }
    ],
    snack: [
      { name: "Sakinalu or boiled corn / chana chaat", diet: "vegan", budget: "low", ingredients: ["rice flour", "sesame", "corn", "chickpeas", "lemon"], recipe: "Toss steamed sweet corn or chickpeas with chaat masala, onion, and lemon." }
    ]
  },
  "Maharashtra": {
    breakfast: [
      { name: "Kanda poha with lemon and sev", diet: "vegan", budget: "low", ingredients: ["poha", "onion", "mustard", "peanut", "turmeric", "lemon"], recipe: "Rinse flattened rice, temper mustard seeds, curry leaves, onion, and turmeric, toss gently with lemon." },
      { name: "Sabudana khichdi or thalipeeth with curd", diet: "vegetarian", budget: "low", ingredients: ["sabudana", "multigrain flour", "peanut", "potato", "curd"], recipe: "Pat spiced multigrain thalipeeth dough onto a tawa, roast crisp, and serve with fresh curd." },
      { name: "Misal pav or egg bhurji pav", diet: "non-vegetarian", budget: "low", ingredients: ["moth beans", "egg", "bread", "wheat", "onion", "tomato"], recipe: "Sauté spiced onions, tomatoes, and eggs (or sprouted matki usal) and serve with toasted ladi pav." }
    ],
    lunch: [
      { name: "Maharashtrian thali: jowar/wheat poli, varan bhaat, bharli vangi, and koshimbir", diet: "vegetarian", budget: "low", ingredients: ["wheat", "jowar", "rice", "toor dal", "brinjal", "curd", "peanut"], recipe: "Serve plain tempered toor dal over rice alongside whole-wheat poli, brinjal masala, and cucumber koshimbir." },
      { name: "Kolhapuri chicken or Malvani fish curry with bhakri", diet: "non-vegetarian", budget: "medium", ingredients: ["chicken", "fish", "rice", "coconut", "onion", "garlic"], recipe: "Simmer meat or fish in roasted coconut-spice Malvani masala and serve with bhakri or steamed rice." }
    ],
    dinner: [
      { name: "Zunka bhakri with garlic-chilli thecha", diet: "vegan", budget: "low", ingredients: ["besan", "jowar", "bajra", "onion", "garlic"], recipe: "Cook spiced gram-flour zunka with sautéed onions and pair with warm millet bhakri." },
      { name: "Chapati with matki usal and vegetable sabzi", diet: "vegan", budget: "low", ingredients: ["wheat", "moth beans", "onion", "tomato"], recipe: "Simmer sprouted matki in mild Maharashtrian goda masala and serve with chapati." }
    ],
    snack: [
      { name: "Roasted makhana or bhel puri", diet: "vegan", budget: "low", ingredients: ["puffed rice", "onion", "tomato", "tamarind", "mint"], recipe: "Mix crisp puffed rice with chopped veggies, mint chutney, and sweet-tangy tamarind." }
    ]
  },
  "Gujarat": {
    breakfast: [
      { name: "Methi thepla with spiced curd", diet: "vegetarian", budget: "low", ingredients: ["wheat", "fenugreek", "besan", "curd", "turmeric"], recipe: "Knead whole-wheat flour with fresh fenugreek leaves and spices; cook thin on a tawa and serve with curd." },
      { name: "Khaman dhokla or handvo with green chutney", diet: "vegan", budget: "low", ingredients: ["besan", "rice", "lentils", "mustard", "sesame", "mint"], recipe: "Steam airy gram-flour dhokla, temper with mustard seeds and curry leaves, and serve with coriander-mint chutney." }
    ],
    lunch: [
      { name: "Gujarati dal-bhat with rotli, shaak (bhindi/aloo), and chaas", diet: "vegetarian", budget: "low", ingredients: ["wheat", "rice", "toor dal", "okra", "curd", "jaggery"], recipe: "Serve sweet-tangy toor dal with steamed rice, soft phulka rotli, seasonal vegetable shaak, and buttermilk." }
    ],
    dinner: [
      { name: "Moong dal khichdi with kadhi and bajra rotlo", diet: "vegetarian", budget: "low", ingredients: ["rice", "moong dal", "bajra", "curd", "besan"], recipe: "Simmer comforting yellow moong khichdi and pair with lightly spiced yogurt-besan kadhi." }
    ],
    snack: [
      { name: "Roasted khakhra or masala murmura", diet: "vegan", budget: "low", ingredients: ["wheat", "puffed rice", "turmeric", "peanut"], recipe: "Pair crisp whole-wheat khakhra with herbal tea or masala puffed rice." }
    ]
  },
  "Delhi": {
    breakfast: [
      { name: "Moong dal cheela with paneer stuffing and mint chutney", diet: "vegetarian", budget: "low", ingredients: ["moong dal", "paneer", "ginger", "mint", "coriander"], recipe: "Spread soaked yellow moong batter like a savory crepe, fill with spiced crumbled paneer, and serve with mint chutney." },
      { name: "Aloo or gobi paratha with fresh curd and pickle", diet: "vegetarian", budget: "low", ingredients: ["wheat", "potato", "cauliflower", "curd", "ghee"], recipe: "Stuff whole-wheat dough with spiced potato or cauliflower, roast on a tawa, and serve with cooling curd." },
      { name: "Masala omelette with multigrain toast", diet: "non-vegetarian", budget: "low", ingredients: ["egg", "wheat", "bread", "onion", "tomato", "green chilli"], recipe: "Whisk eggs with onion, tomato, and coriander; cook fluffy and serve with toasted whole-wheat bread." }
    ],
    lunch: [
      { name: "Rajma chawal with kachumber salad", diet: "vegan", budget: "low", ingredients: ["kidney beans", "rice", "tomato", "onion", "cucumber"], recipe: "Simmer red kidney beans in thick onion-tomato-ginger gravy and serve over steamed basmati rice with fresh salad." },
      { name: "Chole or dal tadka with jeera rice and raita", diet: "vegetarian", budget: "low", ingredients: ["chickpeas", "toor dal", "rice", "curd", "cumin"], recipe: "Serve tempered yellow dal or spiced chickpeas with cumin rice and boondi raita." },
      { name: "Tandoori chicken with roomali/wheat roti and mint chutney", diet: "non-vegetarian", budget: "medium", ingredients: ["chicken", "curd", "wheat", "lemon", "mint"], recipe: "Roast yogurt-spice marinated chicken until charred and juicy; serve with wheat roti and salad." }
    ],
    dinner: [
      { name: "Palak paneer or dal makhani with whole-wheat roti", diet: "vegetarian", budget: "medium", ingredients: ["spinach", "paneer", "wheat", "urad dal", "tomato"], recipe: "Simmer soft paneer cubes in spiced spinach puree and serve with warm tandoori/tawa rotis." },
      { name: "Mix veg sabzi with dal tadka and phulka", diet: "vegan", budget: "low", ingredients: ["wheat", "moong dal", "cauliflower", "peas", "carrot"], recipe: "Toss seasonal vegetables with cumin and turmeric; pair with light lentil tadka and phulkas." }
    ],
    snack: [
      { name: "Sprouted chana or shakarkandi chaat", diet: "vegan", budget: "low", ingredients: ["chickpeas", "sweet potato", "lemon", "chaat masala"], recipe: "Toss boiled chana or roasted sweet potato with lemon juice, black salt, and coriander." }
    ]
  },
  "Punjab": {
    breakfast: [
      { name: "Paneer or gobhi stuffed paratha with lassi/curd", diet: "vegetarian", budget: "low", ingredients: ["wheat", "paneer", "cauliflower", "curd", "butter"], recipe: "Stuff whole-wheat rotis with spiced paneer or cauliflower and serve warm with fresh curd." },
      { name: "Besan cheela or boiled egg bhurji with roti", diet: "non-vegetarian", budget: "low", ingredients: ["besan", "egg", "wheat", "onion", "tomato"], recipe: "Sauté spiced egg bhurji or crisp gram-flour cheela with onions and green chillies." }
    ],
    lunch: [
      { name: "Rajma or chole with basmati rice and onion salad", diet: "vegan", budget: "low", ingredients: ["kidney beans", "chickpeas", "rice", "onion", "tomato"], recipe: "Slow-simmer kidney beans or Amritsari chickpeas in aromatic whole spices and serve with steamed rice." },
      { name: "Sarson ka saag with makki ki roti", diet: "vegetarian", budget: "low", ingredients: ["mustard greens", "spinach", "cornmeal", "butter", "garlic"], recipe: "Simmer mustard greens and spinach with garlic and ginger; serve with warm cornmeal rotis." },
      { name: "Butter chicken or tandoori chicken with wheat naan/roti", diet: "non-vegetarian", budget: "medium", ingredients: ["chicken", "tomato", "butter", "cream", "wheat", "curd"], recipe: "Simmer char-grilled chicken in velvety tomato-fenugreek gravy and serve with wheat roti." }
    ],
    dinner: [
      { name: "Yellow dal tadka with baingan bharta and phulka", diet: "vegan", budget: "low", ingredients: ["moong dal", "brinjal", "wheat", "onion", "tomato"], recipe: "Char-roast eggplant, mash with sautéed onions and tomatoes, and serve with dal and wheat phulkas." }
    ],
    snack: [
      { name: "Roasted chana or paneer tikka skewers", diet: "vegetarian", budget: "low", ingredients: ["chickpeas", "paneer", "curd", "bell pepper"], recipe: "Grill yogurt-marinated paneer and bell peppers or enjoy crunchy spiced roasted chana." }
    ]
  },
  "Uttar Pradesh": {
    breakfast: [
      { name: "Bedmi poori or dal paratha with aloo sabzi", diet: "vegan", budget: "low", ingredients: ["wheat", "urad dal", "potato", "cumin"], recipe: "Serve spiced potato curry with flaky wheat-lentil flatbread." },
      { name: "Poha or daliya khichdi with peanuts", diet: "vegan", budget: "low", ingredients: ["poha", "wheat", "peanut", "peas", "onion"], recipe: "Simmer cracked wheat with seasonal peas and cumin for a light filling morning meal." }
    ],
    lunch: [
      { name: "Arhar dal tadka with jeera rice, aloo gobhi, and roti", diet: "vegan", budget: "low", ingredients: ["toor dal", "rice", "wheat", "potato", "cauliflower"], recipe: "Tempered arhar dal with cumin rice, dry spiced potato-cauliflower, and whole-wheat rotis." },
      { name: "Lucknowi biryani or chicken korma with roti", diet: "non-vegetarian", budget: "medium", ingredients: ["chicken", "basmati rice", "wheat", "curd", "cardamom"], recipe: "Aromatic saffron-cardamom rice cooked gently with spiced chicken." }
    ],
    dinner: [
      { name: "Tehri (spiced vegetable rice) with cucumber raita", diet: "vegetarian", budget: "low", ingredients: ["rice", "potato", "peas", "cauliflower", "curd"], recipe: "One-pot turmeric-spiced rice cooked with potatoes and green peas, served with curd." }
    ],
    snack: [
      { name: "Kala chana chaat or roasted peanuts", diet: "vegan", budget: "low", ingredients: ["chickpeas", "onion", "tomato", "lemon", "peanut"], recipe: "Toss boiled black chickpeas with diced tomato, onion, cumin, and lemon." }
    ]
  },
  "Rajasthan": {
    breakfast: [
      { name: "Poha or moong dal chilla with coriander chutney", diet: "vegan", budget: "low", ingredients: ["poha", "moong dal", "onion", "coriander"], recipe: "Crisp spiced lentil pancakes or light turmeric poha with fresh coriander chutney." },
      { name: "Bejad roti with curd or garlic chutney", diet: "vegetarian", budget: "low", ingredients: ["wheat", "besan", "jowar", "garlic", "curd"], recipe: "Nutritious multigrain flatbread paired with tangy garlic chutney and curd." }
    ],
    lunch: [
      { name: "Dal baati with gatte ki sabzi and buttermilk", diet: "vegetarian", budget: "low", ingredients: ["wheat", "besan", "toor dal", "moong dal", "curd", "ghee"], recipe: "Serve mixed panchmel dal with gram-flour gatte in spiced yogurt gravy and warm rotis or baati." },
      { name: "Laal maas with bajra or wheat roti", diet: "non-vegetarian", budget: "medium", ingredients: ["mutton", "wheat", "bajra", "curd", "garlic", "red chilli"], recipe: "Slow-cook tender meat in smoky Rajasthani red chilli-garlic gravy and serve with roti." }
    ],
    dinner: [
      { name: "Bajra khichdi or ker sangri with phulka", diet: "vegan", budget: "low", ingredients: ["bajra", "moong dal", "wheat", "cumin"], recipe: "Warm pearl millet-moong khichdi or spiced seasonal vegetable stir-fry with phulkas." }
    ],
    snack: [
      { name: "Bikaneri bhujia / moong dal namkeen or chaat", diet: "vegan", budget: "low", ingredients: ["moth bean", "besan", "chickpeas", "lemon"], recipe: "Light roasted lentil mix or sprouted moong salad with lemon." }
    ]
  },
  "West Bengal": {
    breakfast: [
      { name: "Luchi or whole-wheat paratha with cholar dal", diet: "vegan", budget: "low", ingredients: ["wheat", "maida", "chana dal", "coconut", "cumin"], recipe: "Simmer Bengal gram dal with ginger, bay leaf, and coconut bits; pair with crisp flatbread." },
      { name: "Chirer polao (flattened rice with vegetables and peanuts)", diet: "vegan", budget: "low", ingredients: ["poha", "peanut", "peas", "carrot", "ginger"], recipe: "Toss soaked thick poha with sautéed carrots, peas, ginger, and crunchy peanuts." }
    ],
    lunch: [
      { name: "Steamed rice with musoor dal, aloo posto, and begun bhaja", diet: "vegan", budget: "low", ingredients: ["rice", "masoor dal", "potato", "poppy seeds", "brinjal"], recipe: "Serve light red-lentil dal over rice with creamy poppy-seed potatoes and pan-seared brinjal." },
      { name: "Bengali fish curry (maacher jhol) with steamed rice", diet: "non-vegetarian", budget: "medium", ingredients: ["fish", "rice", "potato", "tomato", "turmeric", "mustard oil"], recipe: "Simmer river fish with potato wedges, ginger, cumin, and mustard oil; serve hot with rice." }
    ],
    dinner: [
      { name: "Phulka roti with aloor dom or chana masala", diet: "vegan", budget: "low", ingredients: ["wheat", "potato", "chickpeas", "tomato", "ginger"], recipe: "Pair soft wheat rotis with fragrant Bengali-style spiced baby potatoes." },
      { name: "Kosha chicken or dim (egg) curry with chapati", diet: "non-vegetarian", budget: "medium", ingredients: ["chicken", "egg", "wheat", "onion", "tomato", "garlic"], recipe: "Slow-braise chicken or boiled eggs in caramelized onion-ginger gravy; serve with chapati." }
    ],
    snack: [
      { name: "Jhal muri (spiced puffed rice with mustard oil)", diet: "vegan", budget: "low", ingredients: ["puffed rice", "mustard oil", "onion", "cucumber", "peanut", "chana"], recipe: "Toss puffed rice with chopped onion, cucumber, boiled chana, coriander, and a drop of mustard oil." }
    ]
  },
  "Goa": {
    breakfast: [
      { name: "Poee or bhakri with patal bhaji (spiced white peas)", diet: "vegan", budget: "low", ingredients: ["wheat", "white peas", "coconut", "turmeric"], recipe: "Simmer white vatana peas with coconut-coriander masala and serve with whole-wheat poee." }
    ],
    lunch: [
      { name: "Goan fish curry (xitt kodi) with ukde rice", diet: "non-vegetarian", budget: "medium", ingredients: ["fish", "rice", "coconut", "tamarind", "kokum", "turmeric"], recipe: "Blend fresh coconut, Kashmiri chilli, and tamarind into velvety curry with fish steaks and serve with parboiled rice." },
      { name: "Goan vegetable xacuti or alsande tonak with rice", diet: "vegan", budget: "low", ingredients: ["rice", "black-eyed peas", "coconut", "mixed vegetables"], recipe: "Simmer seasonal veggies or cowpeas in roasted coconut-spice gravy and serve with steamed rice." }
    ],
    dinner: [
      { name: "Sanna or chapati with mushroom xacuti", diet: "vegan", budget: "medium", ingredients: ["rice", "wheat", "mushroom", "coconut", "onion"], recipe: "Sauté mushrooms in aromatic Goan coconut xacuti masala and pair with chapatis." }
    ],
    snack: [
      { name: "Steamed sweet corn or Goan cutlets", diet: "vegan", budget: "low", ingredients: ["corn", "potato", "peas", "bread crumbs"], recipe: "Pan-seared spiced potato-pea cutlets served hot with mint chutney." }
    ]
  },
  "Assam": {
    breakfast: [
      { name: "Jolpan (komal saul or chira with banana and jaggery)", diet: "vegan", budget: "low", ingredients: ["rice", "poha", "banana", "jaggery"], recipe: "Serve soft soaked chira or komal rice with ripe banana and a drizzle of jaggery." },
      { name: "Pitha or vegetable poha with black tea", diet: "vegan", budget: "low", ingredients: ["rice flour", "poha", "sesame", "jaggery", "tea"], recipe: "Light steamed rice cakes or vegetable poha paired with brisk Assam tea." }
    ],
    lunch: [
      { name: "Joha rice with masoor dal, aloo pitika, and khar or greens", diet: "vegan", budget: "low", ingredients: ["rice", "masoor dal", "potato", "mustard oil", "spinach"], recipe: "Serve fragrant rice with red lentil dal, mashed mustard-oil potato pitika, and sautéed greens." },
      { name: "Assamese tenga fish curry (ou tenga / tomato fish) with rice", diet: "non-vegetarian", budget: "medium", ingredients: ["fish", "rice", "tomato", "lemon", "mustard oil"], recipe: "Simmer light tangy fish broth with tomatoes and mustard seeds; serve with steamed rice." }
    ],
    dinner: [
      { name: "Chapati or rice with black-sesame chicken or mixed vegetables", diet: "non-vegetarian", budget: "medium", ingredients: ["wheat", "chicken", "sesame", "ginger", "garlic"], recipe: "Cook ginger-garlic chicken or seasonal veggies with toasted black sesame and serve warm." }
    ],
    snack: [
      { name: "Boiled black chana or steamed corn with Assam tea", diet: "vegan", budget: "low", ingredients: ["chickpeas", "corn", "onion", "lemon"], recipe: "Lightly spiced chana salad with lemon juice alongside hot tea." }
    ]
  },
  "Bihar": {
    breakfast: [
      { name: "Sattu paratha with tomato chokha", diet: "vegan", budget: "low", ingredients: ["wheat", "sattu", "chana", "tomato", "onion", "mustard oil"], recipe: "Stuff whole-wheat parathas with spiced roasted gram flour (sattu) and serve with roasted tomato chokha." },
      { name: "Chura matar (flattened rice with green peas)", diet: "vegan", budget: "low", ingredients: ["poha", "peas", "cumin", "black pepper"], recipe: "Sauté fresh green peas with cumin and pepper, toss with rinsed poha." }
    ],
    lunch: [
      { name: "Litti chokha or dal-bhat with aloo chokha and bhujia", diet: "vegan", budget: "low", ingredients: ["wheat", "sattu", "rice", "toor dal", "potato", "brinjal", "mustard oil"], recipe: "Roast sattu-stuffed wheat littis and serve with smoky mashed brinjal-potato chokha." }
    ],
    dinner: [
      { name: "Roti with dal tadka and spiced cabbage-pea bhujia", diet: "vegan", budget: "low", ingredients: ["wheat", "moong dal", "cabbage", "peas"], recipe: "Light crispy stir-fried cabbage and peas paired with yellow dal and rotis." }
    ],
    snack: [
      { name: "Sattu sharbat or roasted makhana", diet: "vegan", budget: "low", ingredients: ["sattu", "lemon", "cumin", "makhana"], recipe: "Whisk roasted gram flour in chilled water with lemon and roasted cumin, or munch crisp makhana." }
    ]
  },
  "Odisha": {
    breakfast: [
      { name: "Chakuli pitha or bara ghuguni", diet: "vegan", budget: "low", ingredients: ["rice", "urad dal", "white peas", "potato"], recipe: "Cook thin fermented rice-lentil crepes and pair with mild spiced white-pea ghuguni." }
    ],
    lunch: [
      { name: "Dalma (lentils with vegetables) with steamed rice and saga bhaja", diet: "vegan", budget: "low", ingredients: ["rice", "toor dal", "pumpkin", "raw banana", "coconut", "spinach"], recipe: "Simmer toor dal with pumpkin, raw banana, and roasted cumin-coconut; serve over rice." },
      { name: "Odia macha besara (mustard-paste fish curry) with rice", diet: "non-vegetarian", budget: "medium", ingredients: ["fish", "rice", "mustard", "garlic", "tomato"], recipe: "Simmer fish in ground mustard-garlic gravy with tomato and serve with rice." }
    ],
    dinner: [
      { name: "Roti with santula (light sautéed mixed vegetables)", diet: "vegan", budget: "low", ingredients: ["wheat", "potato", "brinjal", "beans", "panch phoron"], recipe: "Cook chopped mixed vegetables gently with five-spice tempering and serve with rotis." }
    ],
    snack: [
      { name: "Mudhi mansha / spiced puffed rice with roasted chana", diet: "vegan", budget: "low", ingredients: ["puffed rice", "chickpeas", "onion", "mustard oil"], recipe: "Crisp puffed rice tossed with chana, onion, and mustard oil." }
    ]
  },
  "Madhya Pradesh": {
    breakfast: [
      { name: "Indori poha with jeeravan, onion, and lemon", diet: "vegan", budget: "low", ingredients: ["poha", "onion", "peas", "fennel", "lemon"], recipe: "Steam soft poha over simmering water with fennel and mustard tempering; sprinkle tangy jeeravan masala." }
    ],
    lunch: [
      { name: "Dal bafla or wheat roti with bhutte ka kees and toor dal", diet: "vegetarian", budget: "low", ingredients: ["wheat", "corn", "toor dal", "curd", "cumin"], recipe: "Sauté grated sweet corn with cumin and spices; pair with dal tadka and whole-wheat rotis." }
    ],
    dinner: [
      { name: "Jowar/wheat roti with palak dal and seasonal sabzi", diet: "vegan", budget: "low", ingredients: ["wheat", "jowar", "spinach", "moong dal"], recipe: "Simple protein-rich spinach moong dal served hot with whole-wheat rotis." }
    ],
    snack: [
      { name: "Bhutte ka kees or spiced roasted chana", diet: "vegan", budget: "low", ingredients: ["corn", "chickpeas", "lemon", "coriander"], recipe: "Spiced sautéed grated sweet corn garnished with coriander and lemon." }
    ]
  }
};

const REGION_FALLBACK_STATE = {
  south: "Tamil Nadu",
  north: "Delhi",
  west: "Maharashtra",
  east: "West Bengal",
  central: "Madhya Pradesh",
  northeast: "Assam"
};

function matchesAllergenOrDislike(dish, restrictedTerms) {
  if (!restrictedTerms.length) return false;
  const hay = `${dish.name} ${(dish.ingredients || []).join(" ")} ${dish.recipe || ""}`.toLowerCase();
  for (const rawTerm of restrictedTerms) {
    const term = rawTerm.toLowerCase().trim();
    if (!term) continue;
    const expanded = ALLERGEN_SYNONYMS[term] || [term];
    for (const token of expanded) {
      const escaped = token.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
      if (new RegExp(`\\b${escaped}s?\\b`, "i").test(hay)) {
        return true;
      }
    }
  }
  return false;
}

function matchesDiet(dishDiet, userDiet) {
  const target = coerceOptionalString(userDiet).toLowerCase();
  if (!target) return true;
  if (target === "vegan") return dishDiet === "vegan";
  if (target === "vegetarian" || target === "veg" || target === "jain") {
    return dishDiet === "vegetarian" || dishDiet === "vegan";
  }
  if (target === "eggetarian") {
    return dishDiet === "vegetarian" || dishDiet === "vegan" || dishDiet.includes("egg");
  }
  return true;
}

function getStateCatalog(locationRecord) {
  const state = locationRecord?.state || locationRecord?.location || "Tamil Nadu";
  if (REGIONAL_CUISINE_CATALOG[state]) {
    return { catalogKey: state, catalog: REGIONAL_CUISINE_CATALOG[state] };
  }
  const fallbackKey = REGION_FALLBACK_STATE[locationRecord?.region] || "Delhi";
  return { catalogKey: fallbackKey, catalog: REGIONAL_CUISINE_CATALOG[fallbackKey] };
}

function parseBudgetLimitInr(rawBudget) {
  const str = coerceOptionalString(rawBudget);
  if (!str) return null;
  const numMatch = str.match(/(\d[\d,]*)/);
  if (!numMatch) return null;
  const val = Number(numMatch[1].replace(/,/g, ""));
  return Number.isFinite(val) ? val : null;
}

function selectDishes({
  catalog,
  mealType,
  dietaryPreference,
  restrictedTerms,
  budgetLimitInr,
  availableIngredients
}) {
  const bucket =
    mealType === "snacks" || mealType === "snack"
      ? catalog.snack || catalog.breakfast
      : catalog[mealType] || catalog.breakfast;

  let candidates = (bucket || []).filter(
    (dish) =>
      matchesDiet(dish.diet, dietaryPreference) &&
      !matchesAllergenOrDislike(dish, restrictedTerms)
  );

  if (budgetLimitInr !== null && budgetLimitInr <= 150) {
    const lowBudget = candidates.filter((d) => d.budget === "low");
    if (lowBudget.length > 0) candidates = lowBudget;
  }

  const availTerms = coerceOptionalString(availableIngredients)
    .toLowerCase()
    .split(/[,;\s]+/)
    .filter((w) => w.length >= 3);

  if (availTerms.length > 0 && candidates.length > 1) {
    candidates = [...candidates].sort((a, b) => {
      const score = (d) => {
        const hay = `${d.name} ${(d.ingredients || []).join(" ")}`.toLowerCase();
        return availTerms.reduce((acc, t) => acc + (hay.includes(t) ? 1 : 0), 0);
      };
      return score(b) - score(a);
    });
  }

  return candidates;
}

const IGNORED_LOCATION_PLACEHOLDERS = new Set([
  "unknown",
  "none",
  "null",
  "undefined",
  "n/a",
  "na",
  "not specified",
  "not provided",
  "not mentioned",
  "unspecified",
  "unstated",
  "india",
  "saved",
  "default",
  "user location",
  "current",
  "current location"
]);

async function resolveFoodLocationOrRequire({
  explicitLocationInput,
  preferenceStore,
  profileId
}) {
  const rawExplicit = coerceOptionalString(explicitLocationInput);
  const explicitStr = IGNORED_LOCATION_PLACEHOLDERS.has(rawExplicit.toLowerCase())
    ? ""
    : rawExplicit;
  if (explicitStr) {
    const parsed = parseIndianLocation(explicitStr) || extractIndianLocationFromText(explicitStr);
    if (!parsed) {
      return {
        ok: false,
        error: "INVALID_INDIAN_LOCATION",
        message: FOOD_LOCATION_REQUIRED_REPLY
      };
    }
    const saved = await preferenceStore.setFoodLocation(profileId, parsed);
    await preferenceStore.clearPendingFoodPrompt(profileId);
    return {
      ok: true,
      locationRecord: saved,
      justSaved: true
    };
  }

  const currentStatus = await preferenceStore.getFoodLocation(profileId);
  if (currentStatus.valid && currentStatus.record) {
    return {
      ok: true,
      locationRecord: currentStatus.record,
      justSaved: false
    };
  }

  return {
    ok: false,
    error: currentStatus.expired ? "FOOD_LOCATION_EXPIRED" : "FOOD_LOCATION_REQUIRED",
    expired: currentStatus.expired,
    requiredReply: FOOD_LOCATION_REQUIRED_REPLY,
    message: FOOD_LOCATION_REQUIRED_REPLY
  };
}

export function createLifestyleTools({
  preferenceStore,
  profileId = "default",
  webSearchTool = null,
  fetchWebpageTool = null,
  nowProvider = () => new Date()
} = {}) {
  const suggestDressColors = {
    name: "suggestDressColors",
    description: "Suggest dress/outfit colour combinations using occasion, weather, and saved colours without assuming gender or skin tone.",
    parameters: {
      type: "object",
      properties: {
        occasion: {
          type: "string",
          description: "casual, college, office, party, wedding, festive, interview"
        },
        weather: {
          type: "string",
          description: "hot, humid, rainy, cold, or temperature"
        },
        gender: {
          type: "string",
          description: "ONLY if user stated: men, women, or unisex"
        },
        clothingItem: {
          type: "string",
          description: "shirt, dress, kurta, saree, blazer, trousers"
        },
        preferredColors: {
          type: "string",
          description: "Optional preferred colour"
        },
        budget: {
          type: "string",
          description: "Optional budget"
        }
      }
    },
    function: async (args = {}) => {
      const prefs = await preferenceStore.getPreferences(profileId);
      const occasion = coerceOptionalString(args?.occasion);
      const weather = coerceOptionalString(args?.weather);
      const gender = coerceOptionalString(args?.gender) || prefs.genderPreference || "";
      const clothingItem = coerceOptionalString(args?.clothingItem);
      const preferredColors =
        coerceOptionalString(args?.preferredColors) ||
        (prefs.favouriteClothingColours?.length ? prefs.favouriteClothingColours.join(", ") : "");
      const budget = coerceOptionalString(args?.budget) || prefs.productBudget || "";

      const isHotOrHumid = /\b(?:hot|warm|sunny|humid|summer|3\d)\b/i.test(weather);
      const isRainy = /\b(?:rain|rainy|monsoon|drizzle|wet|storm)\b/i.test(weather);
      const isCold = /\b(?:cold|cool|chilly|winter|breezy)\b/i.test(weather);

      const occasionLower = occasion.toLowerCase();
      const palettes = [];

      if (/\b(?:office|work|formal|interview|business)\b/.test(occasionLower)) {
        palettes.push(
          { top: "Crisp white or ice blue", bottom: "Charcoal grey or navy blue", shoes: "Dark brown or black leather", accessory: "Silver or brown-strap watch" },
          { top: "Powder blue or sage", bottom: "Beige or slate grey", shoes: "Tan loafers or nude block heels", accessory: "Minimal metallic belt or stud earrings" }
        );
      } else if (/\b(?:wedding|festive|traditional|sangeet|reception)\b/.test(occasionLower)) {
        palettes.push(
          { top: "Emerald green or royal navy", bottom: "Ivory, gold, or champagne", shoes: "Gold or tan mojaris / heels", accessory: "Warm gold watch, jhumkas, or brooch" },
          { top: "Maroon, wine, or mustard yellow", bottom: "Cream or beige", shoes: "Metallic bronze or tan sandals", accessory: "Subtle gold accents" }
        );
      } else if (/\b(?:party|evening|night|date)\b/.test(occasionLower)) {
        palettes.push(
          { top: "Midnight black or deep burgundy", bottom: "Charcoal or dark indigo", shoes: "Black chelsea boots, loafers, or strappy heels", accessory: "Silver chain or sleek dial watch" },
          { top: "Olive green or rust", bottom: "Cream or black", shoes: "Clean white sneakers or tan loafers", accessory: "Minimalist metallic bracelet" }
        );
      } else {
        palettes.push(
          { top: "Sky blue, off-white, or sage green", bottom: "Navy, khaki, or light-wash denim", shoes: "White sneakers or tan sandals", accessory: "Classic leather or canvas strap watch" },
          { top: "Dusty rose, lavender, or olive", bottom: "Charcoal, cream, or beige", shoes: "Beige flats, loafers, or white sneakers", accessory: "Sunglasses or canvas tote" }
        );
      }

      if (preferredColors) {
        palettes.unshift({
          top: `${preferredColors} (matching your preference)`,
          bottom: /\b(?:black|navy|dark)\b/i.test(preferredColors) ? "Off-white, beige, or light grey" : "Navy blue, charcoal, or beige",
          shoes: "Clean white sneakers, tan loafers, or neutral flats",
          accessory: "Neutral belt and watch matching the shoe tone"
        });
      }

      const weatherAdvice = isHotOrHumid
        ? "Because it is warm or humid, breathable light tones (white, ice blue, sage, pastel mint, beige) reflect heat and stay fresh longer."
        : isRainy
          ? "For rainy weather, mid-to-dark shades (navy, olive, charcoal, maroon) paired with quick-dry footwear help hide water splashes."
          : isCold
            ? "For cooler weather, rich earth and jewel tones (burgundy, forest green, rust, navy, mustard) layer cleanly."
            : "Balanced neutrals paired with one muted accent colour work across most temperatures.";

      const missingDetails = [];
      if (!occasion) missingDetails.push("occasion (casual, college, office, party, or wedding)");
      if (!clothingItem) missingDetails.push("outfit type (shirt, kurta, dress, saree, etc.)");
      if (!preferredColors) missingDetails.push("favourite colour preferences");
      if (!budget) missingDetails.push("budget if you plan to shop");

      return {
        ok: true,
        occasion: occasion || "general / everyday",
        weatherContext: weather || "not specified",
        savedPreferencesUsed: {
          favouriteClothingColours: prefs.favouriteClothingColours,
          clothingPreferences: prefs.clothingPreferences,
          genderPreference: gender || null
        },
        colourCombinations: palettes.slice(0, 3),
        weatherAdvice,
        missingDetailsToAsk: missingDetails,
        instruction:
          "Suggest 2 to 3 versatile colour combinations from colourCombinations right now, and briefly ask any missingDetailsToAsk (such as occasion or outfit type) to refine further.",
        neutralityNote: "Do not assume the user's gender, skin tone, or appearance; tailor further only if they share them."
      };
    }
  };

  const recommendOutfit = {
    name: "recommendOutfit",
    description: "Recommend complete outfits (top, bottom, shoes, accessories) for men, women, or unisex by occasion and weather.",
    parameters: {
      type: "object",
      properties: {
        occasion: {
          type: "string",
          description: "casual, college, office, party, wedding, daily wear"
        },
        gender: {
          type: "string",
          description: "ONLY if user stated: men, women, or unisex"
        },
        outfitType: {
          type: "string",
          description: "western, ethnic, formal, smart casual, fusion"
        },
        weather: {
          type: "string",
          description: "Optional weather e.g. 32C sunny, rainy, chilly"
        },
        preferredColors: {
          type: "string",
          description: "Optional colour preferences"
        },
        budget: {
          type: "string",
          description: "Optional budget"
        }
      }
    },
    function: async (args = {}) => {
      const prefs = await preferenceStore.getPreferences(profileId);
      const occasion = coerceOptionalString(args?.occasion);
      const gender = coerceOptionalString(args?.gender).toLowerCase() || prefs.genderPreference.toLowerCase();
      const outfitType = coerceOptionalString(args?.outfitType);
      const weather = coerceOptionalString(args?.weather);
      const preferredColors =
        coerceOptionalString(args?.preferredColors) ||
        (prefs.favouriteClothingColours?.length ? prefs.favouriteClothingColours.join(", ") : "");
      const budget = coerceOptionalString(args?.budget) || prefs.productBudget || "";

      const isWarm = /\b(?:hot|warm|sunny|humid|3\d)\b/i.test(weather);
      const isRainy = /\b(?:rain|rainy|monsoon|shower|wet)\b/i.test(weather);
      const isCold = /\b(?:cold|cool|chilly|winter)\b/i.test(weather);
      const occ = occasion.toLowerCase();

      const fabricTip = isWarm
        ? "Choose breathable cotton, linen, or mulmul fabrics and relaxed silhouettes."
        : isRainy
          ? "Pick quick-dry cotton blends, ankle-length hems, and water-resistant footwear."
          : isCold
            ? "Add a lightweight blazer, cardigan, or denim jacket layer."
            : "Light cotton or cotton-linen blends offer all-day comfort.";

      const buildOptions = (targetGender) => {
        if (/\b(?:wedding|festive|traditional)\b/.test(occ)) {
          return targetGender === "women"
            ? [
                "Silk or Chanderi kurta set in emerald green or maroon with ivory palazzo pants, block heels or juttis, and gold jhumkas.",
                "Lightweight pastel organza saree or Anarkali with metallic wedges and a small clutch."
              ]
            : [
                "Ivory or navy linen-cotton kurta paired with cream churidar or straight trousers, tan mojaris, and a leather-strap watch.",
                "Bandhgala or Nehru jacket over a crisp pastel shirt, dark tailored trousers, and brown loafers."
              ];
        }
        if (/\b(?:office|formal|interview|work)\b/.test(occ)) {
          return targetGender === "women"
            ? [
                "Tailored ice-blue cotton shirt tucked into charcoal pleated trousers, nude block heels or loafers, and a structured tote.",
                "Printed cotton straight kurta with ankle-length cigarette pants, tan flats, and minimalist stud earrings."
              ]
            : [
                "Crisp light-blue or white Oxford shirt with charcoal or navy tailored chinos, dark brown leather derbies, matching belt, and silver watch.",
                "Subtle micro-check formal shirt with slate trousers, tan loafers, and a slim leather belt."
              ];
        }
        if (/\b(?:party|evening|date)\b/.test(occ)) {
          return targetGender === "women"
            ? [
                "Deep burgundy or black midi dress with delicate gold jewellery, strappy block heels, and a crossbody bag.",
                "Satin emerald blouse with high-waist cream trousers, heeled sandals, and subtle hoop earrings."
              ]
            : [
                "Olive or midnight-black textured overshirt over a clean white tee, dark slim chinos, and clean white sneakers or chelsea boots.",
                "Burgundy casual shirt with rolled sleeves, dark indigo jeans, and tan suede loafers."
              ];
        }
        // Casual / college / daily
        return targetGender === "women"
          ? [
              "Breathable sage or off-white cotton tunic or tee with straight-fit beige trousers or relaxed denim, white sneakers, and a canvas tote.",
              "Pastel cotton kurti with straight pants, comfortable flats, and a classic wristwatch."
            ]
          : [
              "Sky-blue linen or cotton half-sleeve shirt with beige or navy chinos, clean white sneakers, and a minimalist watch.",
              "Olive or crisp white crew-neck tee layered with an open cotton overshirt, dark relaxed jeans, and casual sneakers."
            ];
      };

      const recommendations = {};
      if (gender === "men" || gender === "male") {
        recommendations.men = buildOptions("men");
      } else if (gender === "women" || gender === "female") {
        recommendations.women = buildOptions("women");
      } else {
        // Do not assume gender — provide balanced options for both men and women
        recommendations.men = buildOptions("men");
        recommendations.women = buildOptions("women");
      }

      const missingDetails = [];
      if (!occasion) missingDetails.push("occasion (casual, college, office, party, or wedding)");
      if (!outfitType) missingDetails.push("preferred style (western, ethnic, or smart casual)");
      if (!preferredColors) missingDetails.push("favourite colours");
      if (!budget) missingDetails.push("budget");

      return {
        ok: true,
        occasion: occasion || "everyday / smart casual",
        weatherApplied: weather || "none provided",
        fabricAndLayeringTip: fabricTip,
        colourPreferenceApplied: preferredColors || null,
        clothingPreferencesApplied: prefs.clothingPreferences,
        budgetApplied: budget || null,
        recommendations,
        missingDetailsToAsk: missingDetails,
        neutralityNote: "Never assume gender, skin tone, or appearance; invite user to specify if they want tailored options."
      };
    }
  };

  const recommendMeals = {
    name: "recommendMeals",
    description: "Recommend regional Indian meals or plans (breakfast, lunch, dinner, snack, daily_plan, weekly_plan). Requires Indian state/city (28-day expiry) and excludes allergies.",
    parameters: {
      type: "object",
      properties: {
        mealType: {
          type: "string",
          description: "breakfast, lunch, dinner, snack, daily_plan, weekly_plan"
        },
        location: {
          type: "string",
          description: "Explicit Indian state/city stated by user; do NOT guess"
        },
        budget: {
          type: "string",
          description: "Optional budget e.g. budget-friendly, under 100 INR"
        },
        availableIngredients: {
          type: "string",
          description: "Optional comma-separated ingredients"
        },
        dietaryPreference: {
          type: "string",
          description: "vegetarian, non-vegetarian, vegan, eggetarian"
        },
        allergies: {
          type: "string",
          description: "Optional comma-separated allergies"
        },
        dislikedIngredients: {
          type: "string",
          description: "Optional disliked ingredients"
        }
      }
    },
    function: async (args = {}) => {
      const locResult = await resolveFoodLocationOrRequire({
        explicitLocationInput: args?.location,
        preferenceStore,
        profileId
      });

      if (!locResult.ok) {
        return locResult;
      }

      const prefs = await preferenceStore.getPreferences(profileId);
      const locationRecord = locResult.locationRecord;
      const { catalogKey, catalog } = getStateCatalog(locationRecord);

      const rawMeal = coerceOptionalString(args?.mealType).toLowerCase().replace(/[\s-]+/g, "_");
      const mealType = ["breakfast", "lunch", "dinner", "snack", "snacks", "daily_plan", "weekly_plan"].includes(rawMeal)
        ? (rawMeal === "snacks" ? "snack" : rawMeal)
        : "breakfast";

      const dietaryPreference =
        coerceOptionalString(args?.dietaryPreference) || prefs.dietaryType || "";
      const requestAllergies = coerceOptionalString(args?.allergies)
        .split(/[,;]+/)
        .map((s) => s.trim())
        .filter(Boolean);
      const requestDislikes = coerceOptionalString(args?.dislikedIngredients)
        .split(/[,;]+/)
        .map((s) => s.trim())
        .filter(Boolean);

      const restrictedTerms = [
        ...(prefs.allergies || []),
        ...(prefs.dislikedIngredients || []),
        ...requestAllergies,
        ...requestDislikes
      ];

      const budgetStr = coerceOptionalString(args?.budget) || prefs.productBudget || "";
      const budgetLimitInr =
        /\b(?:budget|cheap|affordable|low\s*cost|economical)\b/i.test(budgetStr)
          ? 100
          : parseBudgetLimitInr(budgetStr);

      if (mealType === "weekly_plan" || mealType === "daily_plan") {
        const breakfasts = selectDishes({ catalog, mealType: "breakfast", dietaryPreference, restrictedTerms, budgetLimitInr, availableIngredients: args?.availableIngredients });
        const lunches = selectDishes({ catalog, mealType: "lunch", dietaryPreference, restrictedTerms, budgetLimitInr, availableIngredients: args?.availableIngredients });
        const dinners = selectDishes({ catalog, mealType: "dinner", dietaryPreference, restrictedTerms, budgetLimitInr, availableIngredients: args?.availableIngredients });
        const snacks = selectDishes({ catalog, mealType: "snack", dietaryPreference, restrictedTerms, budgetLimitInr, availableIngredients: args?.availableIngredients });

        const daysCount = mealType === "weekly_plan" ? 7 : 1;
        const dayNames = ["Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"];
        const plan = [];
        for (let i = 0; i < daysCount; i++) {
          plan.push({
            day: dayNames[i],
            breakfast: breakfasts[i % Math.max(1, breakfasts.length)]?.name || "Seasonal steamed rice or millet idli",
            lunch: lunches[i % Math.max(1, lunches.length)]?.name || "Regional dal, rice, and vegetable stir-fry",
            snack: snacks[i % Math.max(1, snacks.length)]?.name || "Roasted chana or fresh seasonal fruit",
            dinner: dinners[i % Math.max(1, dinners.length)]?.name || "Whole-wheat chapati with light vegetable curry"
          });
        }

        return {
          ok: true,
          mealType,
          activeFoodLocation: locationRecord.displayLocation || locationRecord.location,
          cuisineRegion: catalogKey,
          locationSavedJustNow: locResult.justSaved,
          locationExpiresAt: locationRecord.expiresAt,
          dietaryPreferenceApplied: dietaryPreference || "all (veg & non-veg options)",
          excludedAllergensAndDislikes: restrictedTerms,
          plan
        };
      }

      const dishes = selectDishes({
        catalog,
        mealType,
        dietaryPreference,
        restrictedTerms,
        budgetLimitInr,
        availableIngredients: args?.availableIngredients
      });

      return {
        ok: true,
        mealType,
        activeFoodLocation: locationRecord.displayLocation || locationRecord.location,
        cuisineRegion: catalogKey,
        locationSavedJustNow: locResult.justSaved,
        locationExpiresAt: locationRecord.expiresAt,
        dietaryPreferenceApplied: dietaryPreference || "all (veg & non-veg options)",
        foodPreferencesApplied: prefs.foodPreferences,
        excludedAllergensAndDislikes: restrictedTerms,
        budgetApplied: budgetStr || null,
        suggestions: dishes.slice(0, 5),
        instruction: `Active food location is '${locationRecord.displayLocation || locationRecord.location}'. Recommend 3 to 5 of these dishes immediately without asking for the user's state or city again.`
      };
    }
  };

  const searchRecipes = {
    name: "searchRecipes",
    description: "Search Indian/everyday recipes using mandatory saved state/city (28-day expiry), diet, allergies, ingredients, and budget.",
    parameters: {
      type: "object",
      properties: {
        dishOrGoal: {
          type: "string",
          description: "Dish or goal e.g. healthy dinner, sambar"
        },
        mealType: {
          type: "string",
          description: "breakfast, lunch, dinner, or snack"
        },
        location: {
          type: "string",
          description: "Explicit Indian state/city stated by user; do NOT guess"
        },
        availableIngredients: {
          type: "string",
          description: "Optional available ingredients"
        },
        budget: {
          type: "string",
          description: "Optional budget"
        },
        allergies: {
          type: "string",
          description: "Optional allergies"
        }
      }
    },
    function: async (args = {}) => {
      const locResult = await resolveFoodLocationOrRequire({
        explicitLocationInput: args?.location,
        preferenceStore,
        profileId
      });

      if (!locResult.ok) {
        return locResult;
      }

      const prefs = await preferenceStore.getPreferences(profileId);
      const locationRecord = locResult.locationRecord;
      const { catalogKey, catalog } = getStateCatalog(locationRecord);
      const dishOrGoal = coerceOptionalString(args?.dishOrGoal) || "healthy meal";

      const requestAllergies = coerceOptionalString(args?.allergies)
        .split(/[,;]+/)
        .map((s) => s.trim())
        .filter(Boolean);
      const restrictedTerms = [
        ...(prefs.allergies || []),
        ...(prefs.dislikedIngredients || []),
        ...requestAllergies
      ];

      const rawMeal = coerceOptionalString(args?.mealType).toLowerCase();
      const targetBuckets = ["breakfast", "lunch", "dinner", "snack"].includes(rawMeal)
        ? [rawMeal]
        : ["breakfast", "lunch", "dinner", "snack"];

      const allSafeDishes = [];
      for (const b of targetBuckets) {
        allSafeDishes.push(
          ...selectDishes({
            catalog,
            mealType: b,
            dietaryPreference: prefs.dietaryType,
            restrictedTerms,
            budgetLimitInr: parseBudgetLimitInr(args?.budget),
            availableIngredients: `${dishOrGoal} ${args?.availableIngredients || ""}`
          })
        );
      }

      let liveWebRecipes = [];
      let searchWarning = null;
      if (webSearchTool && typeof webSearchTool.function === "function") {
        const allergySuffix =
          restrictedTerms.length > 0 ? "" : "";
        const searchQuery = `${dishOrGoal} ${catalogKey} recipe${allergySuffix}`.trim();
        const searchRes = await webSearchTool.function({ query: searchQuery, maxResults: 4 });
        if (searchRes?.ok && Array.isArray(searchRes.results)) {
          liveWebRecipes = searchRes.results
            .filter((r) => !matchesAllergenOrDislike({ name: r.title, recipe: r.snippet }, restrictedTerms))
            .slice(0, 3);
        } else if (searchRes && !searchRes.ok) {
          searchWarning = searchRes.message || "Live web recipe search was unavailable.";
        }
      }

      return {
        ok: true,
        dishOrGoal,
        activeFoodLocation: locationRecord.displayLocation || locationRecord.location,
        cuisineRegion: catalogKey,
        locationSavedJustNow: locResult.justSaved,
        locationExpiresAt: locationRecord.expiresAt,
        excludedAllergensAndDislikes: restrictedTerms,
        regionalRecipes: allSafeDishes.slice(0, 4),
        webRecipeResults: liveWebRecipes,
        ...(searchWarning ? { webSearchNote: searchWarning } : {})
      };
    }
  };

  const recommendCosmetics = {
    name: "recommendCosmetics",
    description: "Recommend skincare, haircare, makeup, lip care, or grooming products (no medical claims); fetches live prices/URLs if needed.",
    parameters: {
      type: "object",
      properties: {
        category: {
          type: "string",
          description: "face_wash, moisturizer, sunscreen, serum, body_wash, shampoo_conditioner, haircare, makeup, lip_care, grooming, skincare"
        },
        gender: {
          type: "string",
          description: "ONLY if stated: men, women, or unisex"
        },
        skinType: {
          type: "string",
          description: "oily, dry, combination, sensitive, normal"
        },
        hairType: {
          type: "string",
          description: "oily scalp, dry, curly, wavy, straight, frizzy"
        },
        budget: {
          type: "string",
          description: "Budget e.g. under ₹300, under 500 INR"
        },
        preferredBrands: {
          type: "string",
          description: "Optional preferred brands"
        },
        fetchLivePrices: {
          type: "boolean",
          description: "True to fetch live prices and URLs via webSearch"
        }
      }
    },
    function: async (args = {}) => {
      const prefs = await preferenceStore.getPreferences(profileId);
      const rawCat = coerceOptionalString(args?.category).toLowerCase().replace(/[\s/-]+/g, "_");
      const category = rawCat || "skincare";
      const gender = coerceOptionalString(args?.gender) || prefs.genderPreference || "";
      const skinType = coerceOptionalString(args?.skinType) || prefs.skinType || "";
      const hairType = coerceOptionalString(args?.hairType) || prefs.hairType || "";
      const budget = coerceOptionalString(args?.budget) || prefs.productBudget || "";
      const preferredBrands =
        coerceOptionalString(args?.preferredBrands) ||
        (prefs.preferredBrands?.length ? prefs.preferredBrands.join(", ") : "");
      const country = prefs.country || "India";

      const isHairCategory = /shampoo|conditioner|hair/i.test(category);
      const missingDetails = [];
      if (isHairCategory && !hairType) {
        missingDetails.push("hair type (straight, wavy, curly, dry, or oily scalp)");
      } else if (!isHairCategory && !skinType && !/makeup|grooming/i.test(category)) {
        missingDetails.push("skin type (oily, dry, combination, sensitive, or normal)");
      }
      if (!budget) missingDetails.push("budget range");

      const categoryLabel = category.replace(/_/g, " ");
      const shouldSearchLive =
        args?.fetchLivePrices !== false &&
        Boolean(webSearchTool && typeof webSearchTool.function === "function");

      let liveProducts = [];
      let searchStatus = "not_requested";
      let searchError = null;

      if (shouldSearchLive) {
        const queryParts = [
          "best",
          categoryLabel,
          gender || "",
          skinType ? `${skinType} skin` : "",
          hairType ? `${hairType} hair` : "",
          budget || "",
          preferredBrands || "",
          country === "India" ? "India price" : country
        ]
          .filter(Boolean)
          .join(" ")
          .replace(/\s+/g, " ")
          .trim();

        const searchRes = await webSearchTool.function({ query: queryParts, maxResults: 5 });
        if (searchRes?.ok && Array.isArray(searchRes.results)) {
          liveProducts = searchRes.results.slice(0, 5);
          searchStatus = "ok";
        } else {
          searchStatus = "failed";
          searchError = searchRes?.message || "Live product search failed or was unavailable.";
        }
      }

      const ingredientGuidance = isHairCategory
        ? {
            focusIngredients: hairType.toLowerCase().includes("dry")
              ? "glycerin, shea butter, argan oil, hydrolyzed proteins, sulphate-free mild cleansers"
              : "mild coco-glucoside cleansers, niacinamide, tea tree or salicylic scalp balance",
            selectionTip: "Compare cleanser mildness, conditioning weight, pack size in ml, and price per 100 ml."
          }
        : {
            focusIngredients:
              category === "sunscreen"
                ? "SPF 50, PA+++ or PA++++ broad-spectrum UV filters, lightweight non-greasy finish"
                : skinType.toLowerCase().includes("oily")
                  ? "niacinamide, salicylic acid (0.5–2%), lightweight gel hydration, non-comedogenic base"
                  : skinType.toLowerCase().includes("dry") || skinType.toLowerCase().includes("sensitive")
                    ? "ceramides, hyaluronic acid, glycerin, panthenol, fragrance-free mild surfactants"
                    : "glycerin, gentle pH-balanced cleansers, niacinamide or hyaluronic acid",
            selectionTip: "Compare active ingredients, pack quantity (ml/g), price per unit, and suitability for your skin type."
          };

      return {
        ok: true,
        category: categoryLabel,
        genderSegment: gender || "not specified (support both men and women options)",
        savedPreferencesUsed: {
          skinType: skinType || null,
          hairType: hairType || null,
          cosmeticPreferences: prefs.cosmeticPreferences,
          preferredBrands: preferredBrands || null,
          budget: budget || null,
          currency: prefs.currency || "INR"
        },
        ingredientGuidance,
        liveSearchStatus: searchStatus,
        liveProductResults: liveProducts,
        ...(searchError ? { liveSearchError: searchError } : {}),
        missingDetailsToAsk: missingDetails,
        instruction:
          "Recommend 2 to 4 concrete options from liveProductResults with prices and source URLs right now, explain why each fits based on ingredients/quantity/suitability, and politely ask for any missingDetailsToAsk (such as skin or hair type) at the end.",
        safetyDisclaimer:
          "Cosmetic and general grooming guidance only. Do not make medical claims or guarantee treatment of acne, eczema, hair loss, or any medical skin condition. Never invent prices or specs not shown in liveProductResults."
      };
    }
  };

  const compareProducts = {
    name: "compareProducts",
    description: "Compare 2+ skincare, cosmetic, or grooming products side-by-side using live search without inventing specs.",
    parameters: {
      type: "object",
      properties: {
        products: {
          type: "array",
          items: { type: "string" },
          description: "Product names to compare"
        },
        category: {
          type: "string",
          description: "sunscreen, moisturizer, face wash, serum, cosmetics"
        },
        criteria: {
          type: "string",
          description: "Focus e.g. ingredients, SPF, price, skin suitability"
        }
      }
    },
    function: async (args = {}) => {
      const prefs = await preferenceStore.getPreferences(profileId);
      const category = coerceOptionalString(args?.category) || "skincare product";
      const criteria = coerceOptionalString(args?.criteria) || "ingredients, quantity, price, suitability";
      const products = Array.isArray(args?.products)
        ? args.products.map((p) => coerceOptionalString(p)).filter(Boolean)
        : [];

      if (!webSearchTool || typeof webSearchTool.function !== "function") {
        return {
          ok: false,
          error: "SEARCH_UNAVAILABLE",
          message: "Live web search is unavailable right now, so I cannot verify live product comparison details."
        };
      }

      const comparisonTargets =
        products.length >= 2
          ? products.slice(0, 3)
          : products.length === 1
            ? [products[0], `top ${category} alternative India`]
            : [`best ${category} comparison India price ingredients`];

      const settled = await Promise.all(
        comparisonTargets.map(async (target) => {
          const query =
            products.length === 0
              ? target
              : `${target} ${category === "skincare product" ? "" : category} price ingredients ml India`.replace(/\s+/g, " ").trim();
          const res = await webSearchTool.function({ query, maxResults: 4 });
          return { target, res };
        })
      );

      const findings = [];
      let anySuccess = false;
      for (const entry of settled) {
        if (entry.res?.ok && Array.isArray(entry.res.results) && entry.res.results.length > 0) {
          anySuccess = true;
          findings.push({
            productQuery: entry.target,
            searchSource: entry.res.source,
            results: entry.res.results.slice(0, 4)
          });
        } else {
          findings.push({
            productQuery: entry.target,
            error: entry.res?.message || "No verified results found."
          });
        }
      }

      let fetchedPage = null;
      if (anySuccess && fetchWebpageTool && typeof fetchWebpageTool.function === "function") {
        const firstUrl = findings.find((f) => f.results?.[0]?.url)?.results?.[0]?.url;
        if (firstUrl && !/news\.google\.com/i.test(firstUrl)) {
          const page = await fetchWebpageTool.function({ url: firstUrl, focus: criteria });
          if (page?.ok) {
            fetchedPage = {
              url: page.url,
              title: page.title,
              excerpt: String(page.content || "").slice(0, 1800)
            };
          }
        }
      }

      if (!anySuccess) {
        return {
          ok: false,
          error: "COMPARISON_SEARCH_FAILED",
          products: comparisonTargets,
          message: "I could not verify live specifications or prices from web search right now. Please check specific product names or try again shortly."
        };
      }

      return {
        ok: true,
        category,
        criteria,
        userContext: {
          skinType: prefs.skinType || null,
          hairType: prefs.hairType || null,
          budget: prefs.productBudget || null,
          currency: prefs.currency || "INR"
        },
        findings,
        ...(fetchedPage ? { detailPage: fetchedPage } : {}),
        instruction:
          "Compare two or more concrete products found in findings side-by-side (ingredients, texture, SPF/PA if applicable, quantity, price, and suitability) right now without asking the user to name brands first.",
        verificationRule:
          "Only report ingredients, SPF/PA ratings, textures, pack sizes, and prices explicitly present in the search findings. Clearly state if any spec could not be verified."
      };
    }
  };

  const managePreferences = {
    name: "managePreferences",
    description: "View, save, update, delete, or clear saved user preferences. Confirm user permission (confirmed=true) before saving.",
    parameters: {
      type: "object",
      properties: {
        action: {
          type: "string",
          description: "view, save, update, delete, clear"
        },
        confirmed: {
          type: "boolean",
          description: "True ONLY when user asked or permitted saving/updating"
        },
        favouriteClothingColours: {
          type: "array",
          items: { type: "string" },
          description: "Favourite clothing colours"
        },
        clothingPreferences: {
          type: "array",
          items: { type: "string" },
          description: "Clothing styles"
        },
        foodPreferences: {
          type: "array",
          items: { type: "string" },
          description: "Food/cuisine likes"
        },
        dietaryType: {
          type: "string",
          description: "vegetarian, non-vegetarian, eggetarian, vegan, jain"
        },
        allergies: {
          type: "array",
          items: { type: "string" },
          description: "Food allergies"
        },
        dislikedIngredients: {
          type: "array",
          items: { type: "string" },
          description: "Disliked ingredients"
        },
        skinType: {
          type: "string",
          description: "oily, dry, combination, sensitive, normal"
        },
        hairType: {
          type: "string",
          description: "straight, wavy, curly, dry, oily scalp"
        },
        cosmeticPreferences: {
          type: "array",
          items: { type: "string" },
          description: "e.g. fragrance-free, matte, paraben-free"
        },
        preferredBrands: {
          type: "array",
          items: { type: "string" },
          description: "Preferred brands"
        },
        productBudget: {
          type: "string",
          description: "e.g. under ₹300, ₹500-₹1000"
        },
        currency: {
          type: "string",
          description: "Currency code e.g. INR, USD"
        },
        country: {
          type: "string",
          description: "Country e.g. India"
        },
        genderPreference: {
          type: "string",
          description: "ONLY if stated: men, women, unisex"
        },
        deleteFields: {
          type: "array",
          items: { type: "string" },
          description: "Fields to delete for action=delete"
        }
      }
    },
    function: async (args = {}) => {
      const action = coerceOptionalString(args?.action).toLowerCase() || "view";

      if (action === "view" || action === "get" || action === "show") {
        const prefs = await preferenceStore.getPreferences(profileId);
        const foodLocStatus = await preferenceStore.getFoodLocation(profileId);
        return {
          ok: true,
          action: "view",
          preferences: prefs,
          foodLocation: foodLocStatus.valid ? foodLocStatus.record : null,
          foodLocationNote: foodLocStatus.valid
            ? `Active until ${foodLocStatus.record.expiresAt}`
            : foodLocStatus.expired
              ? "Previous food location expired after 28 days."
              : "No saved food location yet."
        };
      }

      if (action === "clear") {
        const cleared = await preferenceStore.clearPreferences(profileId);
        return {
          ok: true,
          action: "clear",
          message: "All saved personal lifestyle preferences have been cleared (food location is managed separately).",
          preferences: cleared
        };
      }

      if (action === "delete" || action === "remove") {
        const FIELD_ALIASES = {
          favouriteclothingcolours: "favouriteClothingColours",
          favoriteclothingcolors: "favouriteClothingColours",
          favouritecolours: "favouriteClothingColours",
          favoritecolors: "favouriteClothingColours",
          colours: "favouriteClothingColours",
          colors: "favouriteClothingColours",
          clothingpreferences: "clothingPreferences",
          clothing: "clothingPreferences",
          foodpreferences: "foodPreferences",
          food: "foodPreferences",
          dietarytype: "dietaryType",
          diet: "dietaryType",
          allergies: "allergies",
          allergy: "allergies",
          dislikedingredients: "dislikedIngredients",
          dislikes: "dislikedIngredients",
          skintype: "skinType",
          skin: "skinType",
          hairtype: "hairType",
          hair: "hairType",
          cosmeticpreferences: "cosmeticPreferences",
          cosmetics: "cosmeticPreferences",
          preferredbrands: "preferredBrands",
          brands: "preferredBrands",
          productbudget: "productBudget",
          budget: "productBudget",
          currency: "currency",
          country: "country",
          genderpreference: "genderPreference",
          gender: "genderPreference"
        };
        const rawDeleteFields = Array.isArray(args?.deleteFields)
          ? args.deleteFields
          : typeof args?.deleteFields === "string"
            ? args.deleteFields.split(/[,;]+/)
            : [];
        const deleteFields = rawDeleteFields
          .map((f) => coerceOptionalString(f))
          .filter(Boolean)
          .map((f) => FIELD_ALIASES[f.toLowerCase().replace(/[\s_-]+/g, "")] || f);
        if (deleteFields.length === 0) {
          return {
            ok: false,
            error: "MISSING_DELETE_FIELDS",
            message: "Please specify which preference fields you want to delete."
          };
        }
        const updated = await preferenceStore.deletePreferences(profileId, deleteFields);
        return {
          ok: true,
          action: "delete",
          deletedFields: deleteFields,
          preferences: updated
        };
      }

      if (action === "save" || action === "update" || action === "set") {
        if (args?.confirmed !== true) {
          return {
            ok: false,
            error: "PERMISSION_REQUIRED",
            message:
              "Ask the user for permission before saving new personal preferences to their profile."
          };
        }

        const updateFields = {};
        const allowedKeys = [
          "favouriteClothingColours",
          "clothingPreferences",
          "foodPreferences",
          "dietaryType",
          "allergies",
          "dislikedIngredients",
          "skinType",
          "hairType",
          "cosmeticPreferences",
          "preferredBrands",
          "productBudget",
          "currency",
          "country",
          "genderPreference"
        ];
        for (const key of allowedKeys) {
          if (args[key] !== undefined && args[key] !== null) {
            updateFields[key] = args[key];
          }
        }

        if (Object.keys(updateFields).length === 0) {
          return {
            ok: false,
            error: "NO_PREFERENCE_FIELDS",
            message: "No preference values were provided to save."
          };
        }

        const updated = await preferenceStore.updatePreferences(profileId, updateFields, {
          mergeArrays: action === "save" ? false : true
        });
        return {
          ok: true,
          action,
          savedAt: nowProvider().toISOString(),
          preferences: updated
        };
      }

      return {
        ok: false,
        error: "UNSUPPORTED_PREFERENCE_ACTION",
        message: `Unsupported preference action "${action}". Use view, save, update, delete, or clear.`
      };
    }
  };

  return [
    suggestDressColors,
    recommendOutfit,
    recommendMeals,
    searchRecipes,
    recommendCosmetics,
    compareProducts,
    managePreferences
  ];
}
